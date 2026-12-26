// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue;

import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AutoHealStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ProvisioningSlotKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProvisioningSlotValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.testlogging.LogCapture;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.fsm.MembershipDeltaProjector.membershipDeltaProjector;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Membership v2 / E2: the CTM is now a pure ACTUATOR driven by the `LeaderReconciler`
/// (spec §7). The slot-occupancy reconcile loop is retired — `reconcile()` is a no-op and
/// `provisionReplacement`/`drainNode` route directly to `NodeLifecycleManager`. These tests
/// pin the surviving actuator surface plus the `setDesiredSize` config-atom write and the
/// auto-heal toggle, replacing the deleted slot-era `SnapshotDrivenDeficitTest`.
class ClusterTopologyManagerActuatorTest {
    /// RFC-0017 C1 — desired topology replaced the core-only scalar; tests that only care about a
    /// core count build a single-source entry.
    private static java.util.List<org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry> coreTopology(int count) {
        return java.util.List.of(new org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry("primary", "core", count));
    }

    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId PEER_A = nodeId("node-a").unwrap();
    private static final NodeId PEER_B = nodeId("node-b").unwrap();
    private static final NodeId PEER_C = nodeId("node-c").unwrap();
    private static final NodeId PEER_D = nodeId("node-d").unwrap();

    private static final NodeInfo INFO_SELF = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
    private static final NodeInfo INFO_A = NodeInfo.nodeInfo(PEER_A, NodeAddress.nodeAddress("localhost", 5001).unwrap());
    private static final NodeInfo INFO_B = NodeInfo.nodeInfo(PEER_B, NodeAddress.nodeAddress("localhost", 5002).unwrap());
    private static final NodeInfo INFO_C = NodeInfo.nodeInfo(PEER_C, NodeAddress.nodeAddress("localhost", 5003).unwrap());
    private static final NodeInfo INFO_D = NodeInfo.nodeInfo(PEER_D, NodeAddress.nodeAddress("localhost", 5004).unwrap());

    private StubSnapshotSource snapshotSource;
    private TopologyObserver observer;
    private RecordingLifecycleManager lifecycleManager;
    private RecordingClusterStore clusterStore;
    private ClusterTopologyManager ctm;
    private final CopyOnWriteArrayList<NodeId> drainCommandSinkCalls = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<NodeId> drainCommandClearCalls = new CopyOnWriteArrayList<>();
    private static final NodeId PEER_E = nodeId("node-e").unwrap();
    private static final Set<NodeId> SPARE_FIVE = Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_E);
    private static final Set<NodeId> ALL_SIX = Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D, PEER_E);
    private static final String CLUSTER = "c1050";
    private static final TimeSpan PATIENCE = timeSpan(5).seconds();
    private static final TimeSpan HOUR = timeSpan(1).hours();
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF);
    /// #1050 / #1062 — the membership and liveness evidence the CTM consults before an irreversible reap.
    /// Mutable, so a test can move the cluster between a drain and its expiry, which is the defect's shape.
    private final AtomicReference<Set<NodeId>> coreCountedMembers = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> trackedMembers = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> swimAliveNodes = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> transportConnectedNodes = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> inFlightNodes = new AtomicReference<>(Set.of());
    private final AtomicInteger configuredCoreCount = new AtomicInteger(5);
    /// Counts reads of the transport evidence, so a test can prove a deferral's re-checks STOP.
    private final AtomicInteger transportReads = new AtomicInteger();
    /// Same for the raw-SWIM evidence: a reap that stopped reading it was ABANDONED, not merely deferred.
    private final AtomicInteger swimReads = new AtomicInteger();

    /// Timers, retries and awaits run on this clock; it moves only inside a call of the test.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @BeforeEach
    void setUp() {
        snapshotSource = new StubSnapshotSource();
        var config = new TopologyConfig(SELF,
                                        5,
                                        timeSpan(60).seconds(),
                                        timeSpan(1).seconds(),
                                        List.of(INFO_SELF, INFO_A, INFO_B, INFO_C, INFO_D));
        var observerRouter = quietRouter();
        observer = TopologyObserver.topologyObserver(config, observerRouter, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        lifecycleManager = new RecordingLifecycleManager();
        clusterStore = new RecordingClusterStore();
        clusterStore.seed(5);
        ctm = ctmWithDrainGrace(AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT);
    }

    /// The production-wired CTM with a chosen drain grace (`provisioningTimeout` schedules the grace-terminate
    /// backstop, and also derives the activation-replay grace and the reap re-check interval). Reads the stub
    /// evidence in the mutable fields above.
    private ClusterTopologyManager ctmWithDrainGrace(TimeSpan drainGrace) {
        return ctmWithDrainGrace(drainGrace, drainCommandSinkCalls::add, stubLiveness());
    }

    private MembershipLiveness stubLiveness() {
        return MembershipLiveness.membershipLiveness(coreCountedMembers::get,
                                                     trackedMembers::get,
                                                     this::swimAlive,
                                                     this::transportConnected,
                                                     inFlightNodes::get,
                                                     configuredCoreCount::get,
                                                     _ -> Option.none());
    }

    private boolean transportConnected(NodeId nodeId) {
        transportReads.incrementAndGet();

        return transportConnectedNodes.get().contains(nodeId);
    }

    private boolean swimAlive(NodeId nodeId) {
        swimReads.incrementAndGet();

        return swimAliveNodes.get().contains(nodeId);
    }

    /// Variant whose DRAIN sink and evidence are supplied by the caller — the real-membership tests route the
    /// drain through a real `MembershipFsm` and read its projections, as `AetherNode` does.
    private ClusterTopologyManager ctmWithDrainGrace(TimeSpan drainGrace,
                                                     Consumer<NodeId> drainSink,
                                                     MembershipLiveness liveness) {
        return ctmWithDrainGrace(drainGrace, drainSink, liveness, System::currentTimeMillis);
    }

    /// As above, on a chosen clock: the lifecycle sweep's rate is measured on it, so a test moves time without waiting for it.
    private ClusterTopologyManager ctmWithDrainGrace(TimeSpan drainGrace,
                                                     Consumer<NodeId> drainSink,
                                                     MembershipLiveness liveness,
                                                     LongSupplier clock) {
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), drainGrace).unwrap();

        var manager = ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                             lifecycleManager,
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshotSource,
                                                             clusterStore::current,
                                                             clusterStore::apply,
                                                             () -> ClusterPhase.NORMAL,
                                                             clock,
                                                             DrainSink.synchronous(drainSink, _ -> {}),
                                                             drainCommandClearCalls::add,
                                                             clusterStore::autoHealState,
                                                             liveness);
        // This actuator fixture models a completed voter handoff. Tests below independently
        // vary transport/SWIM/counting evidence; none may bypass those retirement checks.
        manager.setRetirementRefusal(node -> node.equals(SELF) ? Option.some("self is never retired") : Option.none());
        manager.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(
            () -> Option.some(new org.pragmatica.cluster.state.kvstore.LeaderValue(SELF, 1)),
            key -> key instanceof AutoHealStateKey ? clusterStore.autoHealState().map(value -> (AetherValue) value)
                : clusterStore.current().map(value -> (AetherValue) value), clusterStore::apply));
        return manager;
    }

    /// Lets scheduled work run for `window` before an ABSENCE is asserted. Used only where no positive signal
    /// exists; each such test states the margin it relies on.
    private void settleFor(TimeSpan window) {
        time.advance(window);
    }

    private void awaitClearedExactlyOnce(NodeId target) {
        time.until(() -> drainCommandClearCalls.contains(target), PATIENCE);
        assertThat(drainCommandClearCalls).as("the backstop clears the DRAIN command exactly once, in every branch")
                                          .containsExactly(target);
    }

    @Test
    void provisionReplacement_invokesProvisionNodeOnce_withThreePartPeers() {
        ctm.activate();
        var result = ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_C), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(lifecycleManager.provisionCount.get())
                .as("non-empty topology yields a single provisionNode call")
                .isEqualTo(1);
        var peers = lifecycleManager.lastSpec().context().peers().or("");
        assertThat(peers)
                .as("PEERS list is populated from the live topology")
                .isNotEmpty();
        for (var entry : peers.split(",")) {
            assertThat(entry.split(":"))
                    .as("each PEERS entry is a 3-part id:host:port tuple")
                    .hasSize(3);
        }
    }

    /// #678 — the cold-path fallback (`clusterMembers` empty) must not seed a discovered-but-dead
    /// peer into PEERS. PEER_A and PEER_B are both discovered (SWIM gossip added them to the dial
    /// set), but the latched snapshot's `coreMemberIds` — the observed-reachability projection
    /// (`MembershipFsm.coreObservedMembers` in production) — only carries SELF and PEER_A. PEER_B
    /// models a just-killed host that stays "discovered" forever but never completed a QUIC
    /// handshake / SWIM ALIVE: before the fix, `isDiscoveredPeer` alone would have let it into the
    /// replacement's PEERS list regardless.
    @Test
    void provisionReplacement_coldPath_excludesDiscoveredButUnreachablePeer() {
        ctm.activate();
        observer.handleDiscoveredNodes(new NetworkMessage.DiscoveredNodes(SELF, List.of(INFO_A, INFO_B)));
        snapshotSource.setCoreMembers(Set.of(SELF, PEER_A));

        var result = ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(), NodeRole.CORE).await();

        assertThat(result.isSuccess()).isTrue();
        var peers = lifecycleManager.lastSpec().context().peers().or("");
        assertThat(peers)
                .as("cold-path PEERS includes self and the reachable peer")
                .contains(SELF.id(), PEER_A.id());
        assertThat(peers)
                .as("cold-path PEERS excludes a discovered peer with no observed reachability")
                .doesNotContain(PEER_B.id());
    }

    /// Wave 2 / W4 (cluster-topology-overhaul spec): the intended role passed to
    /// `provisionReplacement` is stamped into the `ProvisionContext` verbatim — the provider
    /// boundary derives `AETHER_ROLE` / the `aether.role` label from it, never from a hardcode
    /// or the provisioning host's environment.
    @Test
    void provisionReplacement_stampsIntendedRole_intoProvisionContext() {
        ctm.activate();
        var result = ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_C), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(lifecycleManager.lastSpec().context().role())
                .as("ProvisionContext carries the caller's intended role")
                .isEqualTo("core");
    }

    /// Wave 2 / W4: a WORKER intent flows through unchanged — when worker provisioning lands
    /// (#241), the same path stamps `worker` end-to-end.
    @Test
    void provisionReplacement_workerIntent_stampsWorkerRole() {
        ctm.activate();
        var result = ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_C), Set.of(SELF, PEER_A, PEER_B), NodeRole.WORKER).await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(lifecycleManager.lastSpec().context().role())
                .as("ProvisionContext carries the caller's intended worker role")
                .isEqualTo("worker");
    }

    @Test
    void scheduledWorkerReconciliationRetriesFailureAndStopsAcrossDeactivation() {
        var calls = new AtomicInteger();
        var placement = new CommunityPlacementReconciler() {
            public Promise<Unit> reconcile() {
                return calls.incrementAndGet() == 1
                    ? org.pragmatica.lang.utils.Causes.cause("transient provider observation").promise()
                    : Promise.unitPromise();
            }
            public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry entry) { return Promise.unitPromise(); }
            public Promise<Boolean> onDrainCompleted(NodeId node, String operation) { return Promise.success(false); }
        };
        ctm.installCommunityPlacement(placement);
        ctm.activate();
        var manager = (ClusterTopologyManagerRecord) ctm;
        manager.startWorkerTopologyPolling(timeSpan(20).millis());
        time.until(() -> calls.get() >= 3, PATIENCE);
        ctm.deactivate();
        var stopped = calls.get();
        settleFor(timeSpan(100).millis());
        assertThat(calls.get()).isEqualTo(stopped);
        ctm.activate();
        manager.startWorkerTopologyPolling(timeSpan(20).millis());
        time.until(() -> calls.get() > stopped + 1, PATIENCE);
        ctm.deactivate();
    }

    @Test
    void scheduledTicksCoalesceWhileProviderPassIsOutstanding() {
        var calls = new AtomicInteger();
        var held = Promise.<Unit>promise();
        ctm.installCommunityPlacement(new CommunityPlacementReconciler() {
            public Promise<Unit> reconcile() { return calls.incrementAndGet() == 1 ? held : Promise.unitPromise(); }
            public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry entry) { return Promise.unitPromise(); }
            public Promise<Boolean> onDrainCompleted(NodeId node, String operation) { return Promise.success(false); }
        });
        ctm.activate();
        ((ClusterTopologyManagerRecord) ctm).startWorkerTopologyPolling(timeSpan(20).millis());
        settleFor(timeSpan(100).millis());
        assertThat(calls.get()).isEqualTo(1);
        held.succeed(Unit.unit());
        time.until(() -> calls.get() >= 2, PATIENCE);
        ctm.deactivate();
    }

    @Test
    void stalePassCompletionCannotReleaseNewActivationPass() {
        var calls = new AtomicInteger();
        var oldPass = Promise.<Unit>promise();
        var newPass = Promise.<Unit>promise();
        ctm.installCommunityPlacement(new CommunityPlacementReconciler() {
            public Promise<Unit> reconcile() { return calls.incrementAndGet() == 1 ? oldPass : newPass; }
            public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry entry) { return Promise.unitPromise(); }
            public Promise<Boolean> onDrainCompleted(NodeId node, String operation) { return Promise.success(false); }
        });
        ctm.activate();
        ctm.deactivate();
        ctm.activate();
        assertThat(calls.get()).isEqualTo(2);
        oldPass.succeed(Unit.unit());
        ctm.reconcileWorkerTopology();
        assertThat(calls.get()).isEqualTo(2);
        ctm.deactivate();
        newPass.succeed(Unit.unit());
    }

    @Test
    void duplicateDrainHasOneCommandAndOneGraceEffect() {
        var manager = ctmWithDrainGrace(timeSpan(200).millis());
        manager.activate();
        for (int index = 0; index < 20; index++) {
            assertThat(manager.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await().isSuccess()).isTrue();
        }
        assertThat(drainCommandSinkCalls).containsExactly(PEER_D);
        awaitClearedExactlyOnce(PEER_D);
        settleFor(timeSpan(300).millis());
        assertThat(lifecycleManager.terminateCount.get()).isEqualTo(1);
        assertThat(drainCommandClearCalls).containsExactly(PEER_D);
    }

    @Test
    void oldActivationTimerCannotReapOrClearNewDrain() {
        var manager = ctmWithDrainGrace(timeSpan(200).millis());
        manager.activate();
        manager.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await().unwrap();
        manager.deactivate();
        assertThat(drainCommandClearCalls).as("G43: a deactivating manager ends nothing").isEmpty();
        manager.activate();
        manager.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await().unwrap();
        time.until(() -> drainCommandClearCalls.size() == 1, PATIENCE);
        settleFor(timeSpan(300).millis());
        assertThat(lifecycleManager.terminateCount.get()).as("the old activation's timer reaps nothing, the new drain's grace reaps once").isEqualTo(1);
        assertThat(drainCommandSinkCalls).containsExactly(PEER_D, PEER_D);
        assertThat(drainCommandClearCalls).as("the old activation's timer clears nothing, the new drain's grace clears once").containsExactly(PEER_D);
    }

    @Test
    void missingRetirementProofRefusesDrainEvenWhenLeaderIsActive() {
        ctm.setRetirementRefusal(_ -> Option.some("awaiting certified voter handoff"));
        ctm.activate();
        assertThat(ctm.drainNode(PEER_D, DrainReason.OVERPROVISION_SCALE_DOWN).await().isFailure()).isTrue();
        assertThat(drainCommandSinkCalls).isEmpty();
        assertThat(lifecycleManager.terminateCount.get()).isZero();
    }

    /// #3439: the surplus selector asks [ClusterTopologyManager#drainRefusal] and [ClusterTopologyManager#drainNode] enforces it: one predicate,
    /// so what is asked is what is refused. Each case asks the predicate and then drains the same node and reason, once.
    private void assertOneAnswer(NodeId node, DrainReason reason, boolean refused) {
        var asked = ctm.drainRefusal(node, reason);
        var drained = ctm.drainNode(node, reason).await();

        assertThat(asked.isPresent()).as("the predicate for %s / %s", node, reason).isEqualTo(refused);
        assertThat(drained.isFailure()).as("the choke point for %s / %s", node, reason).isEqualTo(refused);
        asked.onPresent(cause -> assertThat(drained.fold(Cause::message, _ -> "")).as("the same refusal").isEqualTo(cause.message()));
        asked.onPresent(cause -> assertThat(ClusterTopologyManager.isDrainRefusal(cause)).as("the reconciler recognises it as a refusal").isTrue());
    }

    /// #3439: the typed refusal of the leader's own id is recognised too; the choke point answers the voter-handoff refusal first for a leader
    /// that is still a voter, so only a direct question reaches it.
    @Test
    void isDrainRefusal_recognisesTheLeaderSelfRefusal() {
        assertThat(ClusterTopologyManager.isDrainRefusal(new ClusterTopologyManager.LeaderCannotDrainItself(SELF))).isTrue();
    }

    /// #3439: a manager that leaves [ClusterTopologyManager#drainRefusal] on its default drains whatever it is asked, so it refuses nothing.
    @Test
    void drainRefusal_onTheInterfaceDefault_refusesNothing() {
        var manager = (ClusterTopologyManager) Proxy.newProxyInstance(ClusterTopologyManager.class.getClassLoader(),
                                                                      new Class<?>[]{ClusterTopologyManager.class},
                                                                      ClusterTopologyManagerActuatorTest::callTheDefault);

        assertThat(manager.drainRefusal(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).isPresent()).isFalse();
    }

    private static Object callTheDefault(Object proxy, Method method, Object[] args) throws Throwable {
        return InvocationHandler.invokeDefault(proxy, method, args);
    }

    /// #3439: a drain that fails for another reason (a consensus put, a join outcome) is not one of the choke point's refusals.
    @Test
    void isDrainRefusal_isNotAnyOtherDrainFailure() {
        assertThat(ClusterTopologyManager.isDrainRefusal(Causes.cause("consensus put timed out"))).isFalse();
    }

    @Test
    void drainRefusal_isTheChokePointsOwnAnswer_voterHandoffMissing() {
        ctm.setRetirementRefusal(node -> node.equals(PEER_D) ? Option.some("awaiting certified voter handoff") : Option.none());
        ctm.activate();

        assertOneAnswer(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL, true);
        assertOneAnswer(PEER_C, DrainReason.OVERPROVISION_PARTITION_HEAL, false);
    }

    @Test
    void drainRefusal_isTheChokePointsOwnAnswer_pairedReplacementRefusedForSurplusTrimOnly() {
        var pairings = NodeReplacementIndex.nodeReplacementIndex();
        pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                     new AetherValue.NodeReplacementValue(PEER_D, "core", AetherValue.NodeReplacementPhase.JOINING, 0L));
        ctm.setNodeReplacements(pairings);
        ctm.activate();

        assertOneAnswer(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL, true);
        assertOneAnswer(PEER_C, DrainReason.OVERPROVISION_SCALE_DOWN, true);
        assertOneAnswer(PEER_D, DrainReason.JOIN_GRACE_REAP, false);
    }

    @Test
    void drainRefusal_isTheChokePointsOwnAnswer_inactiveManagerAndSelf() {
        assertOneAnswer(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL, true);

        ctm.activate();

        assertOneAnswer(SELF, DrainReason.OVERPROVISION_PARTITION_HEAL, true);
        assertOneAnswer(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL, false);
    }

    /// #1543: the LeaderReconciler surplus drain picks a fresh ephemeral core first — the +1 replacement. While
    /// paired it is refused for every surplus reason; a join-grace reap of a never-joined zombie is not gated.
    @Test
    void drainNode_pairedReplacement_surplusTrimRefused_joinGraceReapProceeds() {
        var pairings = NodeReplacementIndex.nodeReplacementIndex();
        pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                     new AetherValue.NodeReplacementValue(PEER_D, "core", AetherValue.NodeReplacementPhase.JOINING, 0L));
        ctm.setNodeReplacements(pairings);
        ctm.activate();

        assertThat(ctm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await().isFailure()).isTrue();
        assertThat(ctm.drainNode(PEER_D, DrainReason.OVERPROVISION_SCALE_DOWN).await().isFailure()).isTrue();
        assertThat(ctm.drainNode(PEER_C, DrainReason.OVERPROVISION_PARTITION_HEAL).await().isFailure()).isTrue();
        assertThat(drainCommandSinkCalls).isEmpty();

        assertThat(ctm.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await().isSuccess()).isTrue();
        assertThat(drainCommandSinkCalls).containsExactly(PEER_D);
    }

    /// Control: a terminal pairing gates nothing.
    @Test
    void drainNode_terminalPairing_surplusTrimProceeds() {
        var pairings = NodeReplacementIndex.nodeReplacementIndex();
        pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                     new AetherValue.NodeReplacementValue(PEER_D, "core", AetherValue.NodeReplacementPhase.ROLLED_BACK, 0L));
        ctm.setNodeReplacements(pairings);
        ctm.activate();

        assertThat(ctm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await().isSuccess()).isTrue();
        assertThat(drainCommandSinkCalls).containsExactly(PEER_D);
    }

    /// #3626: the leader never queues a drain of its own id, whichever caller asks. The retirement refusal is lifted for
    /// every node, as it is for a core that is no longer an installed voter while it still leads: the window in which a
    /// replacement retirement (`REPLACED`) or the voter-excluded core trim (`OVERPROVISION_SCALE_DOWN`) reaches its own
    /// id. The surplus trim and the join-grace reaper are included so the rule holds for every reason, not per caller. Asked
    /// twice, so the refusal is not the duplicate-drain short cut.
    @ParameterizedTest
    @EnumSource(value = DrainReason.class, names = {"REPLACED", "OVERPROVISION_SCALE_DOWN", "OVERPROVISION_PARTITION_HEAL", "JOIN_GRACE_REAP"})
    void drainNode_ownId_refusedByNameWithNothingQueued(DrainReason reason) {
        var shortGrace = ctmWithDrainGrace(timeSpan(50).millis());
        shortGrace.setRetirementRefusal(_ -> Option.none());
        shortGrace.activate();

        var first = shortGrace.drainNode(SELF, reason).await();
        var second = shortGrace.drainNode(SELF, reason).await();

        assertThat(List.of(first, second)).allSatisfy(result -> assertThat(result.<Object> fold(cause -> cause, _ -> "success"))
                                                                    .isEqualTo(new ClusterTopologyManager.LeaderCannotDrainItself(SELF)));
        assertThat(drainCommandSinkCalls).as("no DRAIN command, so no DEPARTING, for the leader's own id").isEmpty();
        settleFor(timeSpan(300).millis());
        assertThat(lifecycleManager.terminateCount.get()).as("no grace-terminate backstop reaps the leader").isZero();
        assertThat(drainCommandClearCalls).isEmpty();
        shortGrace.deactivate();
    }

    /// #3626: the refusals are one table ordered by specificity, the self-drain cause last. A leader that is still a voter (the
    /// fixture's retirement refusal refuses SELF) is told its retirement awaits the voter handoff, which moves leadership by
    /// itself, never told to stop its process.
    @Test
    void drainNode_ownIdStillVoter_toldTheVoterHandoffNotTheSelfDrain() {
        ctm.activate();

        var refused = ctm.drainNode(SELF, DrainReason.REPLACED).await();

        assertThat(refused.<Object> fold(org.pragmatica.lang.Cause::message, _ -> "success"))
            .isEqualTo("Node retirement awaits certified voter handoff");
        assertThat(drainCommandSinkCalls).isEmpty();
    }

    /// #3626: same table, second row: a leader no longer a voter but paired in an in-flight replacement is told about the
    /// pairing on a surplus trim, before the self-drain cause.
    @Test
    void drainNode_ownIdPaired_surplusTrim_toldThePairingNotTheSelfDrain() {
        var pairings = NodeReplacementIndex.nodeReplacementIndex();
        pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                     new AetherValue.NodeReplacementValue(SELF, "core", AetherValue.NodeReplacementPhase.JOINING, 0L));
        ctm.setNodeReplacements(pairings);
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.activate();

        var refused = ctm.drainNode(SELF, DrainReason.OVERPROVISION_SCALE_DOWN).await();

        assertThat(refused.<Object> fold(org.pragmatica.lang.Cause::message, _ -> "success"))
            .isEqualTo("Node is paired in an in-flight node replacement");
        assertThat(drainCommandSinkCalls).isEmpty();
    }

    /// #3626: the refusal belongs to the manager's own node, not to the target. While the retired core leads, every retry of
    /// its retirement is refused (the replacement planner retries RETIRE_OLD each tick until its phase deadline); once leadership
    /// has moved, the next leader's manager, for which that core is a peer, queues its drain.
    @Test
    void drainNode_ownIdRefused_theNextLeaderDrainsIt() {
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.activate();
        var whileLeading = ctm.drainNode(SELF, DrainReason.REPLACED).await();
        ctm.deactivate();

        var observerRouter = quietRouter();
        observer = TopologyObserver.topologyObserver(new TopologyConfig(PEER_A,
                                                                        5,
                                                                        timeSpan(60).seconds(),
                                                                        timeSpan(1).seconds(),
                                                                        List.of(INFO_SELF, INFO_A, INFO_B, INFO_C, INFO_D)),
                                                     observerRouter,
                                                     snapshotSource,
                                                     TopologyObserver.NEVER_DECOMMISSIONED,
                                                     observerRouter).unwrap();
        var nextLeader = ctmWithDrainGrace(AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT);
        nextLeader.setRetirementRefusal(_ -> Option.none());
        nextLeader.activate();
        var afterHandoff = nextLeader.drainNode(SELF, DrainReason.REPLACED).await();

        assertThat(whileLeading.<Object> fold(cause -> cause, _ -> "success"))
            .isEqualTo(new ClusterTopologyManager.LeaderCannotDrainItself(SELF));
        assertThat(afterHandoff.isSuccess()).as("the next leader drains the retired core").isTrue();
        assertThat(drainCommandSinkCalls).containsExactly(SELF);
        nextLeader.deactivate();
    }

    /// #3626: the rejoin evictions write the DRAIN command through the same sink as `drainNode`, so the leader never queues its
    /// own id there either. A superseded identity joining is evicted (control: the peer); when it is the leader's own id, nothing
    /// is queued. The operator warning is raised after the eviction for both, so its arrival is the signal both ran.
    @Test
    void rejoinEviction_ownId_isNotQueued_peerIs() {
        var raised = new RecordedWarnings();
        ctm.setOperatorWarningSink(raised.sink());
        lifecycleManager.failReadmission(new NodeLifecycleManager.RetiredIdentityRejoined("rejoined", "its-replacement"));
        ctm.activate();

        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(SELF, "worker", HLC));
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(PEER_D, "worker", HLC));

        time.until(() -> raised.delivered().stream()
                                  .filter(warning -> warning.code() == org.pragmatica.utility.warning.OperatorWarningCode.NODE_RETIRED_IDENTITY_REJOINED)
                                  .count() == 2, PATIENCE);
        assertThat(drainCommandSinkCalls).as("the peer is evicted, the leader's own id is not").containsExactly(PEER_D);
    }

    /// #3626: the other rejoin eviction (a re-admission the capacity ledger refuses) writes through the same sink, so it also queues no drain
    /// of this manager's own node. The operator warning is raised after the eviction for both, so its arrival is the signal both ran.
    @Test
    void readmissionRefusedEviction_ownId_isNotQueued_peerIs() {
        var raised = new RecordedWarnings();
        ctm.setOperatorWarningSink(raised.sink());
        lifecycleManager.failReadmission(new NodeLifecycleManager.ReadmissionRefused("the ledger cannot count the slot"));
        ctm.activate();

        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(SELF, "worker", HLC));
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(PEER_D, "worker", HLC));

        time.until(() -> raised.delivered().stream()
                                  .filter(warning -> warning.code() == org.pragmatica.utility.warning.OperatorWarningCode.EXTERNAL_REJOIN_UNRECONCILED)
                                  .count() == 2, PATIENCE);
        assertThat(drainCommandSinkCalls).as("the peer is evicted, the leader's own id is not").containsExactly(PEER_D);
    }

    @Test
    void drainNode_enqueuesDrainCommand_forTarget_withoutSynchronousTerminate() {
        ctm.activate();
        var result = ctm.drainNode(PEER_D, DrainReason.OVERPROVISION_SCALE_DOWN).await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(drainCommandSinkCalls)
                .as("drainNode enqueues the target into the DRAIN command sink (leader ping carries DRAIN)")
                .containsExactly(PEER_D);
        assertThat(lifecycleManager.terminateCount.get())
                .as("terminate is deferred to the grace backstop, not invoked synchronously")
                .isZero();
    }

    @Test
    void reconcile_isNoOpSuccess_invokesNeitherProvisionNorTerminate() {
        ctm.activate();
        var result = ctm.reconcile().await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(lifecycleManager.provisionCount.get()).isZero();
        assertThat(lifecycleManager.terminateCount.get()).isZero();
    }

    /// A source-admission refusal stays visible (recorded as the last provisioning failure, told to the operator) but is not a provider
    /// failure: it never counts toward the source's breaker (spec §8.3) and is paced by its own backoff window, so the source is not asked
    /// again inside the window and is asked again once it elapses. Pre-#2711 it tripped the shared circuit after three.
    @Test
    void sourceAdmissionDeferral_isRecorded_neverCounted_andIsPacedByItsOwnBackoff() {
        var clock = new AtomicLong(1_000L);
        var paced = ctmWithDrainGrace(timeSpan(10).seconds(), drainCommandSinkCalls::add, stubLiveness(), clock::get);
        var members = Set.of(SELF, PEER_A, PEER_B);

        paced.activate();
        lifecycleManager.deferProvision = true;
        for (int attempt = 0; attempt < 5; attempt++) {
            var disposition = paced.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await().unwrap();
            assertThat(disposition).isEqualTo(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CAPACITY_ADMISSION));
        }

        assertThat(lifecycleManager.provisionCount.get()).as("inside the backoff window the source is asked once, not hot-retried").isEqualTo(1);
        assertThat(paced.circuitBreakerState().consecutiveFailures()).as("a refusal is not a provider failure").isZero();
        assertThat(paced.circuitBreakerState().tripped()).isFalse();
        assertThat(paced.circuitBreakerStates()).isEmpty();
        assertThat(paced.lastProvisionFailure().map(ClusterTopologyManager.LastProvisionFailure::cause).or(""))
                .isEqualTo(CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE.message());

        clock.addAndGet(9_999);
        paced.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(lifecycleManager.provisionCount.get()).as("one millisecond short of the window").isEqualTo(1);

        clock.addAndGet(1);
        paced.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(lifecycleManager.provisionCount.get()).as("the window elapsed: the source is asked again").isEqualTo(2);
        assertThat(paced.circuitBreakerState().consecutiveFailures()).as("still never counted").isZero();
    }

    /// The deferral is an operator event, raised once per run of deferrals, and its recovery follows when a replacement is dispatched.
    @Test
    void sourceAdmissionDeferral_raisesOneOperatorEvent_andRecoversOnDispatch() {
        var events = new RecordedWarnings();
        var members = Set.of(SELF, PEER_A, PEER_B);
        var clock = new AtomicLong(1_000L);
        var timed = ctmWithDrainGrace(timeSpan(10).seconds(), drainCommandSinkCalls::add, stubLiveness(), clock::get);

        timed.setOperatorWarningSink(events.sink());
        timed.activate();
        lifecycleManager.deferProvision = true;
        timed.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        clock.addAndGet(10_000);
        timed.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        time.until(() -> !events.delivered().isEmpty(), PATIENCE);
        assertThat(events.delivered()).extracting(warning -> warning.code().code()).as("one event for the run, not one per deferral").containsExactly("provision-admission-deferred");

        lifecycleManager.deferProvision = false;
        clock.addAndGet(10_000);
        timed.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        time.until(() -> events.delivered().size() == 2, PATIENCE);
        assertThat(events.delivered()).extracting(warning -> warning.code().code()).containsExactly("provision-admission-deferred", "provision-admission-resumed");
    }

    /// A complete inventory that is not available yet is a transient wait: visible (counted, held as the current wait) but not a failure
    /// and never counted toward the provider-failure circuit, however many passes it takes. It ends when an admission gets past the inventory.
    @Test
    void inventoryUnavailable_isAWaitNotAFailure_andNeverTripsTheCircuit() {
        ctm.activate();
        lifecycleManager.deferProvision = true;
        lifecycleManager.deferCause = CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE;
        for (int attempt = 0; attempt < 5; attempt++) {
            var disposition = ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await().unwrap();
            assertThat(disposition).isEqualTo(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CAPACITY_ADMISSION));
        }

        assertThat(ctm.circuitBreakerState().consecutiveFailures()).isZero();
        assertThat(ctm.circuitBreakerState().tripped()).isFalse();
        assertThat(ctm.inventoryWaits()).isEqualTo(5);
        assertThat(ctm.lastProvisionFailure().isPresent()).as("a wait is not the last provisioning failure").isFalse();
        assertThat(ctm.inventoryWait().map(ClusterTopologyManager.LastProvisionFailure::cause).or(""))
                .isEqualTo(CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE.message());
        assertThat(lifecycleManager.provisionCount.get()).as("every pass still reached admission").isEqualTo(5);

        lifecycleManager.deferCause = CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE;
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).as("an admission past the inventory ends the wait").isFalse();

        ctm.resetCircuitBreaker("test");
        lifecycleManager.deferCause = CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE;
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).isTrue();
        lifecycleManager.deferProvision = false;
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).as("a dispatched provision ends the wait").isFalse();
        assertThat(ctm.inventoryWaits()).isEqualTo(6);
    }

    /// A status must not report a wait that no longer exists: it ends with the activation, and with a change of circumstance (a node
    /// became ready) that heals the deficit without any admission being attempted.
    @Test
    void inventoryWait_endsWithADeactivation_andWithANodeBecomingReady() {
        var members = Set.of(SELF, PEER_A, PEER_B);

        ctm.activate();
        lifecycleManager.deferProvision = true;
        lifecycleManager.deferCause = CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE;
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).isTrue();

        ctm.onNodeReady(PEER_D);
        assertThat(ctm.inventoryWait().isPresent()).as("a node became ready: the deficit healed").isFalse();

        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).isTrue();
        ctm.deactivate();
        assertThat(ctm.inventoryWait().isPresent()).as("the activation that waited has ended").isFalse();
    }

    /// v2711 survivor 9 (c07): a reset of one source is a change of circumstance too; it ends the recorded inventory wait and resets the
    /// provisioner's state, exactly as the reset of every source does.
    @Test
    void resetOfOneSource_endsTheInventoryWait_andResetsTheProvisionerState() {
        var resets = new java.util.concurrent.atomic.AtomicInteger();

        ctm.activate();
        lifecycleManager.onResetProvisionerState(resets::incrementAndGet);
        lifecycleManager.deferProvision = true;
        lifecycleManager.deferCause = CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE;
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        assertThat(ctm.inventoryWait().isPresent()).isTrue();

        ctm.resetCircuitBreaker("test", Option.some(org.pragmatica.aether.environment.SourceName.DEFAULT));

        assertThat(ctm.inventoryWait().isPresent()).as("the wait ended with the reset").isFalse();
        assertThat(resets.get()).as("the provisioner state was reset once").isEqualTo(1);
    }

    /// v2711 survivor 9 (c01): a joined node belongs to the source its replacement was provisioned in, even when the lifecycle's committed
    /// placement names another one; the join closes that source's breaker and leaves the other's.
    @Test
    void nodeReady_closesTheBreakerOfTheSourceItsReplacementWasProvisionedIn() {
        var members = Set.of(SELF, PEER_A, PEER_B);
        var first = org.pragmatica.aether.environment.SourceName.sourceName("eu-1").unwrap();
        var second = org.pragmatica.aether.environment.SourceName.sourceName("eu-2").unwrap();
        var replacement = NodeId.randomNodeId();
        lifecycleManager.committedSources.put(PEER_A, first);
        lifecycleManager.committedSources.put(PEER_B, second);
        lifecycleManager.committedSources.put(replacement, second);

        ctm.activate();
        lifecycleManager.failProvisions();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_A), members, NodeRole.CORE).await();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_B), members, NodeRole.CORE).await();
        assertThat(ctm.circuitBreakerStates().keySet()).containsExactly("eu-1", "eu-2");
        lifecycleManager.allowProvisions();
        var disposition = ctm.provisionReplacement(replacement, Option.some(PEER_A), members, NodeRole.CORE).await();
        ctm.onNodeReady(replacement);

        assertThat(disposition.unwrap()).isInstanceOf(ProvisionDisposition.Dispatched.class);
        assertThat(ctm.circuitBreakerStates().keySet()).as("the replacement's source closed, not the committed one").containsExactly("eu-2");
    }

    /// v2711 survivor 9 (c01): a joined node that was no replacement belongs to the source committed for it.
    @Test
    void nodeReady_withoutAReplacement_closesTheBreakerOfItsCommittedSource() {
        var members = Set.of(SELF, PEER_A, PEER_B);
        var first = org.pragmatica.aether.environment.SourceName.sourceName("eu-1").unwrap();
        var second = org.pragmatica.aether.environment.SourceName.sourceName("eu-2").unwrap();
        lifecycleManager.committedSources.put(PEER_A, first);
        lifecycleManager.committedSources.put(PEER_B, second);
        ctm.activate();
        lifecycleManager.failProvisions();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_A), members, NodeRole.CORE).await();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.some(PEER_B), members, NodeRole.CORE).await();

        ctm.onNodeReady(PEER_A);

        assertThat(ctm.circuitBreakerStates().keySet()).as("its committed source closed, the other kept").containsExactly("eu-2");
    }

    /// The operator events of the lifecycle (the release of an abandoned dispatch) reach the sink the node gives the manager: the manager
    /// hands its sink on to the lifecycle it owns.
    @Test
    void setOperatorWarningSink_isHandedOnToTheLifecycle() {
        var sink = org.pragmatica.utility.warning.OperatorWarningSink.handingOffTo(_ -> {});

        ctm.setOperatorWarningSink(sink);

        assertThat(lifecycleManager.warningSink).isSameAs(sink);
    }

    /// Control: another caller's inventory initialization in progress never counted, and still does not.
    @Test
    void fleetInventoryInitializing_neverTripsTheProviderFailureCircuit() {
        ctm.activate();
        lifecycleManager.deferProvision = true;
        lifecycleManager.deferCause = new FleetInventoryInitializing();
        for (int attempt = 0; attempt < 5; attempt++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), Set.of(SELF, PEER_A, PEER_B), NodeRole.CORE).await();
        }

        assertThat(ctm.circuitBreakerState().consecutiveFailures()).isZero();
        assertThat(ctm.circuitBreakerState().tripped()).isFalse();
    }

    private static AetherValue.CommunityPlacementOperationValue placementOperation() {
        return new AetherValue.CommunityPlacementOperationValue("operation", "community", NodeId.randomNodeId(), "default", Option.none(),
                                                                "binding", Option.none(), "", AetherValue.PlacementOperationPhase.CREATE_REQUESTED,
                                                                new org.pragmatica.cluster.state.kvstore.LeaderValue(SELF, 1), 1L, 1L, "");
    }

    /// #1404: a placement create that cannot be dispatched says why with a typed pre-dispatch refusal, which the community reconciler
    /// reads as "retry the same identity", never as an uncertain create.
    @Test
    void provisionPlacementNode_whileInactive_isTheTypedInactiveAuthorityRefusal() {
        var refused = ctm.provisionPlacementNode(placementOperation()).await();

        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("provisioned without authority"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.INACTIVE_AUTHORITY));
        assertThat(lifecycleManager.provisionCount.get()).isZero();
    }

    @Test
    void provisionPlacementNode_withUnparsableCommittedConfiguration_isTheTypedInvalidConfigurationRefusal() {
        coreCountedMembers.set(Set.of(SELF, PEER_A, PEER_B));
        clusterStore.current.set(Option.some(new ClusterConfigValue(Option.some("this is [not valid toml"), "", "1.0.0", coreTopology(5), 3, 9, "test", 7L, 0L)));
        var configured = ctmWithDrainGrace(AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT);
        configured.activate();

        var refused = configured.provisionPlacementNode(placementOperation()).await();

        refused.onSuccess(_ -> org.junit.jupiter.api.Assertions.fail("provisioned from an unreadable configuration"));
        refused.onFailure(cause -> assertThat(cause).isEqualTo(CapacityControlledLifecycle.AdmissionFailure.INVALID_CONFIGURATION));
        assertThat(lifecycleManager.provisionCount.get()).isZero();
        configured.deactivate();
    }

    @Test
    void provisionReplacement_consecutiveFailures_tripCircuit_andSuppressFurtherProvisioning() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        var countAfterTrip = lifecycleManager.provisionCount.get();
        // Further calls while the circuit is open must NOT reach provisionNode.
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();

        assertThat(countAfterTrip)
                .as("three failing provisions each reach provisionNode before the cap trips")
                .isEqualTo(3);
        assertThat(lifecycleManager.provisionCount.get())
                .as("once the circuit is open, no further provisionNode calls are made")
                .isEqualTo(3);
        assertThat(ctm.circuitBreakerState().tripped())
                .as("the circuit breaker is reported tripped after the cap")
                .isTrue();
    }

    /// #148 — operator reset clears the tripped circuit so provisioning resumes.
    @Test
    void resetCircuitBreaker_afterTrip_allowsProvisioningAgain() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        assertThat(ctm.circuitBreakerState().tripped()).isTrue();

        ctm.resetCircuitBreaker("test-reset");

        assertThat(ctm.circuitBreakerState().tripped())
                .as("operator reset clears the tripped circuit")
                .isFalse();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(lifecycleManager.provisionCount.get())
                .as("provisioning resumes after the reset (4th provisionNode reached)")
                .isEqualTo(4);
    }

    /// #148 — a node becoming ready resets the failure run (the crash-loop ended), re-opening
    /// provisioning.
    @Test
    void onNodeReady_afterTrip_resetsCircuit() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        assertThat(ctm.circuitBreakerState().tripped()).isTrue();

        ctm.onNodeReady(PEER_A);

        assertThat(ctm.circuitBreakerState().tripped())
                .as("a node becoming ready resets the provisioning circuit")
                .isFalse();
    }

    /// #148 / reconciler-under-load — a confirmed `NodeJoined` membership decision on the active
    /// (leader) CTM routes to `onNodeReady`, resetting the provisioning circuit. A genuine
    /// replacement reaching live MEMBER is provisioning-success evidence: it clears the
    /// consecutive-failure run that a rapid multi-node loss tripped, un-stalling auto-heal — the
    /// previously-dead wire (`onNodeReady` had zero production callers) the symmetric `NodeRemoved`
    /// reap edge already had.
    @Test
    void onMembershipDecision_nodeJoined_whileActive_resetsTrippedCircuit() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        assertThat(ctm.circuitBreakerState().tripped()).isTrue();

        ctm.onMembershipDecision(MembershipDecision.nodeJoined(PEER_C, List.of(SELF, PEER_A, PEER_B)));

        assertThat(ctm.circuitBreakerState().tripped())
                .as("a confirmed core join resets the tripped provisioning circuit")
                .isFalse();
        lifecycleManager.allowProvisions();
        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        assertThat(lifecycleManager.provisionCount.get())
                .as("provisioning resumes after the confirmed-join reset (4th provisionNode reached)")
                .isEqualTo(4);
    }

    /// #148 / reconciler-under-load — the confirmed-join reset is leader-owned (single-writer
    /// rule), mirroring the `NodeRemoved` reap gate. An inactive (non-leader) CTM ignores
    /// membership decisions, so a `NodeJoined` never resets its circuit.
    @Test
    void onMembershipDecision_nodeJoined_whileInactive_doesNotResetCircuit() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        assertThat(ctm.circuitBreakerState().tripped()).isTrue();

        ctm.deactivate();
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(PEER_C, List.of(SELF, PEER_A, PEER_B)));

        assertThat(ctm.circuitBreakerState().tripped())
                .as("an inactive (non-leader) CTM never resets — the active leader owns the join edge")
                .isTrue();
    }

    /// #148 — a successful provision keeps the circuit closed (no false trip).
    @Test
    void provisionReplacement_success_keepsCircuitClosed() {
        ctm.activate();
        var members = Set.of(SELF, PEER_A, PEER_B);

        ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();

        assertThat(ctm.circuitBreakerState().tripped())
                .as("a successful provision never trips the circuit")
                .isFalse();
        assertThat(ctm.circuitBreakerState().consecutiveFailures())
                .as("a successful provision records no failures")
                .isZero();
    }

    /// Auto-heal-wedge fix — once the circuit is OPEN a suppressed `provisionReplacement` resolves to
    /// a success-valued `Deferred(CIRCUIT_OPEN)` disposition (NOT a phantom Dispatched, NOT a failure),
    /// reaches NO `provisionNode`, and records NO new provisioning failure. This is the disposition the
    /// `LeaderReconciler` keys on to REMOVE its in-flight placeholder so the deficit stays visible — the
    /// fix that un-wedges auto-heal once a transient failure burst trips the breaker.
    @Test
    void provisionReplacement_circuitOpen_resolvesDeferred_withoutBootOrNewFailure() {
        ctm.activate();
        lifecycleManager.failProvisions();
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 3; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }
        assertThat(ctm.circuitBreakerState().tripped())
                .as("three failing provisions trip the circuit")
                .isTrue();
        var failuresAfterTrip = ctm.circuitBreakerState().consecutiveFailures();
        var provisionCountAfterTrip = lifecycleManager.provisionCount.get();

        var disposition = ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();

        assertThat(disposition.isSuccess())
                .as("a circuit-open deferral is a success-valued disposition, not a failure")
                .isTrue();
        disposition.onSuccess(value -> assertThat(value)
                .as("the disposition is a Deferred(CIRCUIT_OPEN), so the reconciler removes its placeholder")
                .isEqualTo(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CIRCUIT_OPEN)));
        assertThat(lifecycleManager.provisionCount.get())
                .as("a circuit-open deferral boots nothing — no new provisionNode call")
                .isEqualTo(provisionCountAfterTrip);
        assertThat(ctm.circuitBreakerState().consecutiveFailures())
                .as("a deferral is NOT a failure — the consecutive-failure count is unchanged")
                .isEqualTo(failuresAfterTrip);
    }

    /// #2098: a provision refused only because the fleet inventory is being initialized is a wait, not a provider failure, so however many
    /// ticks hit it, it never counts toward the breaker; control: an ordinary failure does (see the test above).
    @Test
    void provisionReplacement_inventoryInitializing_neverTripsTheCircuit() {
        ctm.activate();
        lifecycleManager.failProvisionsWith(new FleetInventoryInitializing());
        var members = Set.of(SELF, PEER_A, PEER_B);

        for (var i = 0; i < 5; i++) {
            ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();
        }

        assertThat(ctm.circuitBreakerState().tripped()).isFalse();
        assertThat(ctm.circuitBreakerState().consecutiveFailures()).isZero();
        assertThat(lifecycleManager.provisionCount.get()).as("every tick really reached the provider seam").isEqualTo(5);
    }

    /// Auto-heal-wedge fix — a real boot resolves to a success-valued `Dispatched` disposition (a VM is
    /// coming), which is what the `LeaderReconciler` keys on to KEEP its in-flight placeholder.
    @Test
    void provisionReplacement_realBoot_resolvesDispatched() {
        ctm.activate();
        var members = Set.of(SELF, PEER_A, PEER_B);

        var disposition = ctm.provisionReplacement(NodeId.randomNodeId(), Option.none(), members, NodeRole.CORE).await();

        assertThat(disposition.isSuccess()).isTrue();
        disposition.onSuccess(value -> assertThat(value)
                .as("a real boot resolves to Dispatched, so the reconciler keeps its placeholder")
                .isEqualTo(ProvisionDisposition.dispatched(org.pragmatica.aether.config.cluster.SourceProfile.DEFAULT_REPLACEMENT_CEILING)));
    }

    /// #166 — a confirmed `NodeRemoved` membership decision on the active (leader) CTM reaps the
    /// departed node's container so a phantom that would otherwise restart-loop back into
    /// SWIM-HEALTHY cannot resurrect. The reap is idempotent: `terminateNode` is a no-op on an
    /// already-exited node.
    @Test
    void onMembershipDecision_nodeRemoved_whileActive_reapsDepartedContainer() {
        ctm.activate();
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(PEER_C, List.of(SELF, PEER_A, PEER_B)));
        assertThat(lifecycleManager.terminatedNodeIds())
                .as("confirmed removal reaps the departed node's container")
                .containsExactly(PEER_C);
    }

    /// #166 — a `NodeDecommissioned` decision (permanent departure) reaps the container for the
    /// same phantom-prevention reason as `NodeRemoved`.
    @Test
    void onMembershipDecision_nodeDecommissioned_whileActive_reapsDepartedContainer() {
        ctm.activate();
        ctm.onMembershipDecision(MembershipDecision.nodeDecommissioned(PEER_D, List.of(SELF, PEER_A, PEER_B)));
        assertThat(lifecycleManager.terminatedNodeIds())
                .as("confirmed decommission reaps the departed node's container")
                .containsExactly(PEER_D);
    }

    /// #166 — the reap is leader-owned (single-writer rule). A non-active CTM (deactivated / not
    /// leader) ignores membership decisions entirely, so no reap is issued.
    @Test
    void onMembershipDecision_nodeRemoved_whileInactive_doesNotReap() {
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(PEER_C, List.of(SELF, PEER_A, PEER_B)));
        assertThat(lifecycleManager.terminateCount.get())
                .as("an inactive (non-leader) CTM never reaps — the active leader owns the prune")
                .isZero();
    }

    @Test
    void setDesiredSize_writesClusterConfigValueAtom_withIncrementedVersion() {
        ctm.activate();
        var before = clusterStore.currentVersion();
        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.CORE, 7).await();
        assertThat(result.isSuccess()).isTrue();
        var after = clusterStore.current().unwrap();
        assertThat(after.coreCount()).isEqualTo(7);
        assertThat(after.configVersion()).isEqualTo(before + 1);
    }

    @Test
    void setDesiredSize_belowQuorum_rejectedWithoutAtomWrite() {
        ctm.activate();
        var before = clusterStore.currentVersion();
        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.CORE, 2).await();
        assertThat(result.isFailure()).isTrue();
        assertThat(clusterStore.currentVersion()).isEqualTo(before);
    }

    /// #1019 — pins this floor at exactly 3, which the case above cannot do: 2 is refused by a floor
    /// of 3 AND by a floor of 5, so it stays green if someone raises the constant. Three is the
    /// discriminating value.
    ///
    /// It is deliberately ACCEPTED. This is the runtime actuator on a LIVE cluster, so it carries the
    /// STRUCTURAL floor (below three there is no majority quorum), not the 2026-09-12 policy minimum
    /// of 5 — that is enforced where configs are created (`CoreWorkerSplit`). Raising this to 5 would
    /// refuse an existing 3-node cluster's own topology.
    @Test
    void setDesiredSize_three_acceptedSinceThisFloorIsStructural() {
        ctm.activate();
        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.CORE, 3).await();
        assertThat(result.isSuccess()).isTrue();
        assertThat(clusterStore.current().unwrap().coreCount()).isEqualTo(3);
    }

    /// #1019 round-1 review, S2 — this actuator had a floor and NO CEILING, so a scale could grow the
    /// consensus tier past the size `aether cluster init` refuses to author. That made the cap an
    /// authoring convention rather than a property of the cluster: the shipped maximum was reachable
    /// by anyone who could POST a scale.
    ///
    /// The write must not happen either. Asserting only the failed `Result` would leave a
    /// reject-after-write ordering passing, and this is a fenced compare-and-put against the live
    /// cluster config — the store version is the observable that distinguishes the two.
    @Test
    void setDesiredSize_aboveConsensusMaximum_rejectedWithoutAtomWrite() {
        ctm.activate();

        var before = clusterStore.currentVersion();
        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.CORE, 11).await();

        assertThat(result.isFailure()).isTrue();
        assertThat(clusterStore.currentVersion()).isEqualTo(before);
    }

    /// The discriminating boundary: 9 is accepted, 11 is not. Without the accepted half, a cap set too
    /// low passes the refusal test above.
    @Test
    void setDesiredSize_nine_acceptedAtTheConsensusMaximum() {
        ctm.activate();

        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.CORE, 9).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(clusterStore.current().unwrap().coreCount()).isEqualTo(9);
    }

    /// The ceiling is the CORE tier's only. Workers are where capacity beyond the consensus maximum is
    /// meant to go, so a worker scale well past it has to succeed — otherwise the remedy every #1019
    /// error message names does not exist.
    @Test
    void setDesiredSize_workerRoleAboveConsensusMaximum_isAccepted() {
        ctm.activate();

        var result = ctm.setDesiredCount(sourceNameOrDefault("primary"), NodeRole.WORKER, 40).await();

        assertThat(result.isSuccess()).isTrue();
    }

    @Test
    void setAutoHealEnabled_toggleReturnsPriorState() {
        ctm.activate();
        assertThat(ctm.isAutoHealEnabled()).isTrue();
        assertThat(ctm.setAutoHealEnabled(false, "test-disable").await().unwrap()).isTrue();
        assertThat(ctm.isAutoHealEnabled()).isFalse();
        assertThat(ctm.setAutoHealEnabled(true, "test-enable").await().unwrap()).isFalse();
        assertThat(ctm.isAutoHealEnabled()).isTrue();
    }

    /// #1022 — auto-heal creates a BILLABLE server that the operator's cleanup ledger structurally
    /// cannot hold: the ledger is `~/.aether/clusters/<name>/bootstrap-state.json` on the operator's
    /// machine, written by `aether/cli`, while this code runs in `aether-deployment` on a cloud VM in a
    /// module `cli` depends ON. The leader's own journal is the only record it can make, so the
    /// provider's instance id has to appear there — until this fix `asDispatched` took the
    /// `InstanceInfo` and ignored it, and the id of every replacement was dropped on the floor.
    ///
    /// This drives the REAL `provisionReplacement` and captures what the production logger emits. It
    /// deliberately does NOT hand the logger the expected line itself: a fixture that feeds in the
    /// string it then asserts states the intended behaviour rather than probing the actual one, and
    /// would stay green with the production call deleted.
    @Nested
    class ProvisionedInstanceRecording {
        private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";

        private LogCapture appender;

        @BeforeEach
        void attachAppender() {
            appender = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
        }

        @AfterEach
        void detachAppender() {
            appender.close();
        }

        /// The stub provisioner mints `stub-1` as the provider instance id; that id, the new node id and
        /// the role must all reach the journal, because an operator reconciling a bill against a cluster
        /// has only the id to act on.
        @Test
        void provisionReplacement_success_recordsTheProviderInstanceId_withNodeIdAndRole() {
            ctm.activate();
            var newNodeId = NodeId.randomNodeId();

            var result = ctm.provisionReplacement(newNodeId,
                                                  Option.some(PEER_C),
                                                  Set.of(SELF, PEER_A, PEER_B),
                                                  NodeRole.CORE)
                            .await();

            assertThat(result.isSuccess()).as("the stub provisioner succeeds: %s", result).isTrue();
            assertThat(appender.messages())
                    .as("the provider instance id of a billable auto-heal VM must reach the leader's journal")
                    .anyMatch(msg -> msg.contains("instanceId=stub-1")
                                     && msg.contains("nodeId=" + newNodeId.id())
                                     && msg.contains("role=core"));
        }

        /// A provisioning attempt that FAILED created nothing, so recording an instance for it would put
        /// a phantom server in front of an operator. Nothing was billed and nothing may be claimed.
        @Test
        void provisionReplacement_failure_recordsNoInstance() {
            ctm.activate();
            lifecycleManager.failProvisions();

            var result = ctm.provisionReplacement(NodeId.randomNodeId(),
                                                  Option.some(PEER_C),
                                                  Set.of(SELF, PEER_A, PEER_B),
                                                  NodeRole.CORE)
                            .await();

            assertThat(result.isFailure()).as("the stub was told to fail: %s", result).isTrue();
            assertThat(appender.messages())
                    .as("a failed provision created no server, so it must claim no instance id")
                    .noneMatch(msg -> msg.contains("instanceId="));
        }
    }

    /// #1050 R1′ — a surplus drain's grace-terminate reap fires `provisioningTimeout` after the drain, by which
    /// time nodes may have died, leadership may have moved, or the target may have returned to service. Every
    /// drive-level test here goes through the REAL path: `drainNode` schedules the backstop on the shared
    /// scheduler with a short grace. The DRAIN-command clear is the backstop's LAST action, so awaiting it
    /// proves the expiry ran before a "not reaped" assertion is read.
    @Nested
    class DrainGraceRecheck {
        private ClusterTopologyManager shortGraceCtm;

        @BeforeEach
        void activateShortGraceCtm() {
            shortGraceCtm = ctmWithDrainGrace(timeSpan(150).millis());
            shortGraceCtm.activate();
        }

        /// No regression: the drained target is DEPARTING or gone (uncounted, not SWIM-alive), the issuer is
        /// active, and the members that remain are quorum-safe, so the surplus trim reaps.
        @Test
        void surplusDrain_graceExpiry_reapsNonLiveTarget_whenActiveAndQuorumSafe() {
            coreCountedMembers.set(SPARE_FIVE);

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// R1′(b): a deficit no longer blocks the reap of a node that is NOT live — terminating it removes no
        /// capacity. Four of five remain, which is quorum-safe.
        @Test
        void surplusDrain_graceExpiry_reapsNonLiveTarget_evenInDeficit() {
            coreCountedMembers.set(SPARE_FIVE);

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            coreCountedMembers.set(Set.of(SELF, PEER_A, PEER_B, PEER_C));
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// R1′(a): a live, counted target is never reaped — here with the issuer active and spare capacity, the
        /// case in which the round-2 verdict still reaped.
        @Test
        void surplusDrain_graceExpiry_keepsLiveCountedTarget_evenWhenActiveAndQuorumSafe() {
            coreCountedMembers.set(ALL_SIX);
            swimAliveNodes.set(Set.of(PEER_D));

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).as("a surplus trim never kills a live, counted node")
                                                            .isEmpty();
        }

        /// A counted target that raw SWIM no longer sees alive is NOT a live counted member, so the verdict permits
        /// the reap. The reap itself still defers while the node is counted (evidence of life), and completes once
        /// the FSM stops counting it.
        @Test
        void surplusDrain_graceExpiry_countedButSwimDeadTarget_reapedOnceUncounted() {
            var slowCtm = ctmWithDrainGrace(timeSpan(1200).millis());

            slowCtm.activate();
            coreCountedMembers.set(ALL_SIX);
            swimAliveNodes.set(SPARE_FIVE);
            slowCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).as("still counted: the reap is deferred, not executed")
                                                            .isEmpty();

            coreCountedMembers.set(SPARE_FIVE);
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// R1′(a) ordering: a target that is live at expiry is skipped outright, and the grace path schedules no
        /// deferred reap. If it dies moments later, the backstop does not reap it; its death goes through the
        /// departure path or the activation replay, like any other death. The margin is five re-check intervals.
        @Test
        void surplusDrain_graceExpiry_liveTargetAtExpiry_isNotReapedByTheBackstopEvenIfItDiesLater() {
            var slowCtm = ctmWithDrainGrace(timeSpan(1200).millis());

            slowCtm.activate();
            coreCountedMembers.set(ALL_SIX);
            swimAliveNodes.set(ALL_SIX);
            slowCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);
            coreCountedMembers.set(SPARE_FIVE);
            swimAliveNodes.set(SPARE_FIVE);
            settleFor(timeSpan(500).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// R1′(a) refined (verify-1058): LIVE means liveness evidence, not counted membership. The target is DEPARTING
        /// (uncounted) but still SWIM-alive and reachable by the leader's transport, as a target whose DRAIN was never
        /// delivered is. It is never reaped by the backstop, even once it dies afterwards. A verdict keyed on counted
        /// membership would call it not live, defer the reap on its evidence, and reap it when the evidence cleared.
        @Test
        void surplusDrain_graceExpiry_departingButAliveTarget_isNeverReapedByTheBackstop() {
            var slowCtm = ctmWithDrainGrace(timeSpan(1200).millis());

            slowCtm.activate();
            coreCountedMembers.set(SPARE_FIVE);
            swimAliveNodes.set(ALL_SIX);
            transportConnectedNodes.set(Set.of(PEER_D));
            slowCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);
            swimAliveNodes.set(SPARE_FIVE);
            transportConnectedNodes.set(Set.of());
            settleFor(timeSpan(500).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("a DEPARTING-but-alive target is live: the backstop skips it outright")
                                                            .isEmpty();
        }

        /// R1′(b): a deposed issuer never reaps, even a target that is not live.
        @Test
        void surplusDrain_graceExpiry_keepsTarget_whenIssuerNoLongerLeader() {
            coreCountedMembers.set(SPARE_FIVE);

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            shortGraceCtm.deactivate();
            settleFor(timeSpan(600).millis());

            assertThat(drainCommandClearCalls).as("G43: the deposed issuer ends nothing, its grace finds no attempt").isEmpty();
            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// R1′(b): a minority view never reaps.
        @Test
        void surplusDrain_graceExpiry_keepsTarget_whenNotQuorumSafe() {
            coreCountedMembers.set(SPARE_FIVE);

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            coreCountedMembers.set(Set.of(SELF, PEER_A));
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// S2: an unknown configured core size (a count read as 0) is NOT quorum-safe — fail-closed, where the
        /// round-2 formula floored it to 1 and reaped.
        @Test
        void surplusDrain_graceExpiry_keepsTarget_whenConfiguredCoreCountUnknown() {
            coreCountedMembers.set(SPARE_FIVE);
            configuredCoreCount.set(0);

            shortGraceCtm.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// The scope guard: a join-grace zombie is reaped DURING the deficit its replacement was meant to fill,
        /// and nothing else reaps it, so the re-check must not apply to it.
        @Test
        void joinGraceReapDrain_graceExpiry_reapsZombie_evenDuringDeficit() {
            coreCountedMembers.set(Set.of(SELF, PEER_A, PEER_B));

            shortGraceCtm.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// N4: the zombie path never reads membership, so no membership read can delay or break it. Driven on a
        /// active leader; activation reads are excluded from the measured drain phase.
        @Test
        void joinGraceReapDrain_graceExpiry_neverReadsMembership() {
            var membershipReads = new AtomicInteger();
            var countingLiveness = MembershipLiveness.membershipLiveness(() -> countRead(membershipReads),
                                                                         () -> countRead(membershipReads),
                                                                         _ -> false,
                                                                         _ -> false,
                                                                         Set::of,
                                                                         () -> countRead(membershipReads).size(),
                                                                         _ -> Option.none());
            var zombieCtm = ctmWithDrainGrace(timeSpan(150).millis(), drainCommandSinkCalls::add, countingLiveness);

            zombieCtm.activate();
            membershipReads.set(0);
            assertThat(zombieCtm.drainNode(PEER_D, DrainReason.JOIN_GRACE_REAP).await().isSuccess()).isTrue();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
            assertThat(membershipReads.get()).as("a JOIN_GRACE_REAP reap must not depend on any membership read")
                                             .isZero();
        }

        private Set<NodeId> countRead(AtomicInteger reads) {
            reads.incrementAndGet();

            return Set.of();
        }

        @Test
        void graceReapVerdict_nonLiveTarget_activeAndQuorumSafe_reaps() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(true, false, SPARE_FIVE, 5, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.REAP);
        }

        @Test
        void graceReapVerdict_liveCountedTarget_isTargetLive_evenWhenDeposed() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(false, true, ALL_SIX, 5, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.TARGET_LIVE);
        }

        @Test
        void graceReapVerdict_deposedIssuer_isNotLeader() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(false, false, SPARE_FIVE, 5, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.NOT_LEADER);
        }

        @Test
        void graceReapVerdict_belowQuorum_isNotQuorumSafe() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(true, false, Set.of(SELF, PEER_A), 5, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.NOT_QUORUM_SAFE);
        }

        @Test
        void graceReapVerdict_unknownConfiguredCount_isNotQuorumSafe() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(true, false, SPARE_FIVE, 0, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.NOT_QUORUM_SAFE);
        }

        /// The target never counts toward the quorum that permits its own removal: three counted including the
        /// target would be quorum-safe for five, two without it is not.
        @Test
        void graceReapVerdict_targetExcludedFromItsOwnQuorumCount() {
            assertThat(ClusterTopologyManagerRecord.graceReapVerdict(true, false, Set.of(SELF, PEER_A, PEER_D), 5, PEER_D))
                    .isEqualTo(ClusterTopologyManagerRecord.GraceReapVerdict.NOT_QUORUM_SAFE);
        }

        @Test
        void quorumSafe_isAStrictMajorityOfAKnownConfiguredSize() {
            assertThat(ClusterTopologyManagerRecord.quorumSafe(3, 5)).isTrue();
            assertThat(ClusterTopologyManagerRecord.quorumSafe(2, 5)).isFalse();
            assertThat(ClusterTopologyManagerRecord.quorumSafe(2, 3)).isTrue();
            assertThat(ClusterTopologyManagerRecord.quorumSafe(1, 3)).isFalse();
            assertThat(ClusterTopologyManagerRecord.quorumSafe(9, 0)).as("an unknown size is never quorum-safe")
                                                                      .isFalse();
        }
    }

    /// The same grace path over REAL producers: a boot-seeded [MembershipFsm] whose DRAIN routing mirrors
    /// the sink of `DrainAssembly.drainPort`, read through its counted and tracked projections as
    /// `TopologyAssembly.drainGraceLiveness` reads them, and a synchronous `MembershipDeltaProjector` feeding
    /// `onMembershipDecision`. Raw SWIM liveness is the `swimAliveNodes` field, since no SWIM detector runs
    /// here. The FSM's own DEPARTING timeout (#1054) is set to an hour, so it cannot reap inside a test and mask
    /// what the backstop did.
    @Nested
    class DrainGraceWithRealMembership {
        private MembershipFsm fsm;

        @BeforeEach
        void createFsm() {
            fsm = MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis, Long.MAX_VALUE, HOUR, HOUR, HOUR);
        }

        @Test
        void surplusDrain_realMembership_stableCluster_reapsNonLiveTargetAtGraceExpiry() {
            var issuer = issuerCtm();

            swimAliveNodes.set(SPARE_FIVE);
            wireAndSeed(issuer::onMembershipDecision);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// R1′(a) with the target RETURNED to MEMBER (the #1058 interaction: an unacknowledged drain withdrawn
        /// back into the counted set). Spare capacity beside it and an active issuer — the round-2 verdict
        /// reaped here — but a live counted node is never killed by a surplus trim.
        @Test
        void surplusDrain_realMembership_targetReturnedToMember_isNeverReaped_evenWithSpareCapacity() {
            fsm = withdrawingFsm();
            var issuer = issuerCtm();

            swimAliveNodes.set(ALL_SIX);
            wireAndSeed(issuer::onMembershipDecision);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            fsm.onSwimHealthy(PEER_D, 5L);
            awaitWithdrawn(PEER_D);
            awaitClearedExactlyOnce(PEER_D);

            assertThat(fsm.coreCountedMembers()).as("arming: the target is back in the counted set, beside spare capacity")
                                                .containsExactlyInAnyOrderElementsOf(ALL_SIX);
            assertThat(lifecycleManager.terminatedNodeIds()).as("a surplus trim never abruptly kills a live node")
                                                            .isEmpty();
        }

        /// A peer died during the grace AND the target's undelivered drain was withdrawn: live and counted, so never reaped.
        @Test
        void surplusDrain_realMembership_targetStillLiveCountedMember_clusterNeedsIt_notReaped() {
            fsm = withdrawingFsm();
            var issuer = issuerCtm();

            swimAliveNodes.set(Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_D));
            wireAndSeed(issuer::onMembershipDecision);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            fsm.onSwimDeparted(PEER_E, 1L);
            fsm.onSwimHealthy(PEER_D, 5L);
            awaitWithdrawn(PEER_D);
            awaitClearedExactlyOnce(PEER_D);

            assertThat(fsm.coreCountedMembers()).as("arming: the target is a live counted member again")
                                                .containsExactlyInAnyOrder(SELF, PEER_A, PEER_B, PEER_C, PEER_D);
            assertThat(lifecycleManager.terminatedNodeIds()).as("only the dead peer is reaped; the live target is kept")
                                                            .containsExactly(PEER_E);
        }

        /// R1′(b): a peer died during the grace and the target is NOT live. Four of five remain (quorum-safe), so
        /// the target is reaped — a deficit does not keep a halted node's instance alive.
        @Test
        void surplusDrain_realMembership_deficitAtExpiry_nonLiveTargetStillReaped() {
            var issuer = issuerCtm();

            swimAliveNodes.set(Set.of(SELF, PEER_A, PEER_B, PEER_C));
            wireAndSeed(issuer::onMembershipDecision);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            fsm.onSwimDeparted(PEER_E, 1L);
            awaitClearedExactlyOnce(PEER_D);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_E, PEER_D);
        }

        /// The deposed issuer refuses; the target departs AFTER the new leader activated, so `NodeRemoved` finds
        /// an active CTM and it reaps once.
        @Test
        void surplusDrain_realMembership_skippedByDeposedIssuer_targetDeparts_reapedOnceByNewLeader() {
            var issuer = issuerCtm();
            var newLeader = ctmWithDrainGrace(timeSpan(150).millis(), _ -> {}, fsmLiveness());

            swimAliveNodes.set(SPARE_FIVE);
            wireAndSeed(((Consumer<MembershipDecision>) issuer::onMembershipDecision).andThen(newLeader::onMembershipDecision));
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            issuer.deactivate();
            newLeader.activate();
            settleFor(timeSpan(600).millis());

            assertThat(drainCommandClearCalls).as("G43: the deposed issuer ends nothing").isEmpty();
            assertThat(lifecycleManager.terminatedNodeIds()).as("a deposed issuer's backstop refused")
                                                            .isEmpty();

            fsm.onSwimDeparted(PEER_D, 2L);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// The CTO-required case on REAL membership (verify-1058). The drained target refutes a suspicion, which leaves the ordered
        /// departure as it is (#4648), and the reconciler re-drains it, so it is DEPARTING at grace expiry. It is still
        /// SWIM-alive, and the leader's transport to it is connected. It is NOT reaped, and the backstop leaves it alone
        /// even after it halts. A verdict keyed on counted membership reddens this test.
        @Test
        void surplusDrain_realMembership_reDrainedDepartingTarget_swimAliveAndConnected_isNotReaped() {
            var issuer = ctmWithDrainGrace(timeSpan(1200).millis(), fsmRoutedDrainSink(), fsmLiveness());

            swimAliveNodes.set(ALL_SIX);
            transportConnectedNodes.set(Set.of(PEER_D));
            wireAndSeed(issuer::onMembershipDecision);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            fsm.onSwimHealthy(PEER_D, 5L);
            fsm.onDrainRequested(PEER_D);
            awaitClearedExactlyOnce(PEER_D);

            assertThat(fsm.memberStates().get(PEER_D)).as("arming: the re-drained target is DEPARTING at expiry")
                                                      .isEqualTo("Departing");
            assertThat(fsm.coreCountedMembers()).as("arming: DEPARTING is not counted")
                                                .doesNotContain(PEER_D);
            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();

            swimAliveNodes.set(SPARE_FIVE);
            transportConnectedNodes.set(Set.of());
            settleFor(timeSpan(500).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("live at expiry: the backstop never schedules a reap of it")
                                                            .isEmpty();
        }

        private ClusterTopologyManager issuerCtm() {
            return ctmWithDrainGrace(timeSpan(150).millis(), fsmRoutedDrainSink(), fsmLiveness());
        }

        /// An FSM that withdraws an undelivered drain before the drain grace of [#issuerCtm] expires.
        private MembershipFsm withdrawingFsm() {
            return MembershipFsm.membershipFsm(FsmObserver.noop(),
                                               System::currentTimeMillis,
                                               Long.MAX_VALUE,
                                               HOUR,
                                               timeSpan(50).millis(),
                                               HOUR);
        }

        private void awaitWithdrawn(NodeId target) {
            time.until(() -> "Member".equals(fsm.memberStates().get(target)), PATIENCE);
        }

        private MembershipLiveness fsmLiveness() {
            return realMembershipLiveness(fsm);
        }

        private Consumer<NodeId> fsmRoutedDrainSink() {
            return ((Consumer<NodeId>) drainCommandSinkCalls::add).andThen(fsm::onDrainRequested);
        }

        /// Attach the projector BEFORE seeding: the seed's JOINED edges must be announced, because an unannounced
        /// member's death emits no `NodeRemoved`. Seeds six cores for a configured five.
        private void wireAndSeed(Consumer<MembershipDecision> decisionSink) {
            var projector = membershipDeltaProjector(() -> true,
                                                     () -> 1L,
                                                     () -> HLC,
                                                     decisionSink,
                                                     _ -> {},
                                                     _ -> {},
                                                     _ -> {},
                                                     Runnable::run,
                                                     SharedScheduler::schedule);

            fsm.onMembershipDelta(projector::onDelta);
            fsm.seed(ALL_SIX);
        }
    }

    /// The evidence as `TopologyAssembly.drainGraceLiveness` builds it over a real FSM; raw SWIM and transport come
    /// from the stub fields.
    private MembershipLiveness realMembershipLiveness(MembershipFsm membershipFsm) {
        return MembershipLiveness.membershipLiveness(membershipFsm::coreCountedMembers,
                                                     membershipFsm::broadcastEligibleMembers,
                                                     id -> swimAliveNodes.get().contains(id),
                                                     id -> transportConnectedNodes.get().contains(id),
                                                     inFlightNodes::get,
                                                     configuredCoreCount::get,
                                                     id -> membershipFsm.memberDescriptor(id)
                                                                        .map(MemberDescriptor::role));
    }

    /// verify-1057 B1, committed. A refused surplus reap must never leave a billed orphan, even when leadership or
    /// quorum moves before `NodeRemoved` reaches an active CTM. Both tests are the reviewer's orphan probes with
    /// the assertion inverted: at `c974cb3f4` the instance was terminated by nobody. The instance is now reaped
    /// exactly once, by the successor's activation replay (R4).
    @Nested
    class OrphanFreeAcrossLeadershipAndQuorum {
        private static final TimeSpan GRACE = timeSpan(600).millis();

        /// Real FSM and projector with quorum toggled. The issuer loses quorum and deactivates. The halted target
        /// departs while non-quorate, so its REMOVED edge queues. The grace fires on the deposed issuer (refused).
        /// Quorum returns and the projector delivers `NodeRemoved` while EVERY CTM is inactive, so it is dropped.
        /// Only then does the successor activate.
        @Test
        void refusedReap_quorumLostThenRestored_removalDroppedByInactiveCtms_reapedOnceByActivationReplay() {
            var quorate = new AtomicBoolean(true);
            var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis, Long.MAX_VALUE, HOUR, HOUR, HOUR);
            var removedDelivered = new CopyOnWriteArrayList<NodeId>();
            var issuer = ctmWithDrainGrace(GRACE,
                                           ((Consumer<NodeId>) drainCommandSinkCalls::add).andThen(fsm::onDrainRequested),
                                           realMembershipLiveness(fsm));
            var successor = ctmWithDrainGrace(GRACE, _ -> {}, realMembershipLiveness(fsm));
            var projector = membershipDeltaProjector(quorate::get,
                                                     () -> 1L,
                                                     () -> HLC,
                                                     decision -> deliver(decision, issuer, successor, removedDelivered),
                                                     _ -> {},
                                                     _ -> {},
                                                     _ -> {},
                                                     Runnable::run,
                                                     SharedScheduler::schedule);

            clusterStore.seedNamed(5, CLUSTER);
            ALL_SIX.forEach(id -> lifecycleManager.addInstance(id, CLUSTER, "core"));
            swimAliveNodes.set(ALL_SIX);
            fsm.onMembershipDelta(projector::onDelta);
            fsm.seed(ALL_SIX);
            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();

            quorate.set(false);
            issuer.deactivate();
            swimAliveNodes.set(SPARE_FIVE);
            fsm.onSwimDeparted(PEER_D, 2L);
            settleFor(timeSpan(1000).millis());

            assertThat(drainCommandClearCalls).as("G43: the deposed issuer ends nothing").isEmpty();
            assertThat(removedDelivered).as("arming: the REMOVED edge is still queued while non-quorate")
                                        .isEmpty();
            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: the deposed issuer's backstop refused")
                                                            .isEmpty();

            quorate.set(true);
            time.until(() -> removedDelivered.contains(PEER_D), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: NodeRemoved reached only inactive CTMs and was dropped")
                                                            .isEmpty();

            successor.activate();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), timeSpan(10).seconds());

            assertThat(lifecycleManager.terminatedNodeIds()).as("the successor's activation replay reaps the orphan exactly once")
                                                            .containsExactly(PEER_D);
        }

        /// Stub membership, no quorum loss: the successor processed the death while inactive, then the issuer was
        /// deposed and the successor activated.
        @Test
        void refusedReap_successorSawDeathWhileInactive_reapedOnceByActivationReplay() {
            clusterStore.seedNamed(5, CLUSTER);
            ALL_SIX.forEach(id -> lifecycleManager.addInstance(id, CLUSTER, "core"));
            coreCountedMembers.set(SPARE_FIVE);
            trackedMembers.set(ALL_SIX);
            swimAliveNodes.set(ALL_SIX);

            var issuer = ctmWithDrainGrace(GRACE);
            var successor = ctmWithDrainGrace(GRACE);

            issuer.activate();
            issuer.drainNode(PEER_D, DrainReason.OVERPROVISION_PARTITION_HEAL).await();
            trackedMembers.set(SPARE_FIVE);
            swimAliveNodes.set(SPARE_FIVE);
            successor.onMembershipDecision(MembershipDecision.nodeRemoved(PEER_D, List.of(SELF, PEER_A, PEER_B, PEER_C, PEER_E)));
            issuer.deactivate();
            successor.activate();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), timeSpan(10).seconds());

            assertThat(drainCommandClearCalls).as("G43: the deposed issuer ends nothing").isEmpty();
            assertThat(lifecycleManager.terminatedNodeIds()).as("the successor's activation replay reaps the orphan exactly once")
                                                            .containsExactly(PEER_D);
        }

        private void deliver(MembershipDecision decision,
                             ClusterTopologyManager issuer,
                             ClusterTopologyManager successor,
                             List<NodeId> removedDelivered) {
            issuer.onMembershipDecision(decision);
            successor.onMembershipDecision(decision);
            if (decision instanceof MembershipDecision.NodeRemoved removed) {
                removedDelivered.add(removed.nodeId());
            }
        }
    }

    /// #1050 R4 — the one-shot activation replay over the labelled provider inventory. Quorum-safe stub evidence:
    /// five counted for a configured five.
    @Nested
    class ActivationReplay {
        private static final TimeSpan GRACE = timeSpan(150).millis();
        private static final NodeId DEAD = nodeId("node-dead").unwrap();
        private static final NodeId BOOTING = nodeId("node-booting").unwrap();
        private static final NodeId WORKER = nodeId("node-worker").unwrap();
        /// Quorum-safe for a configured five, and deliberately disjoint from every node that owns an instance below
        /// except PEER_E, so each protection in `terminatesOnlyTheUnprotectedCoreInstance` is the ONLY thing guarding
        /// its node. An overlap would let the counted set mask the tracked, SWIM, transport and self checks.
        private static final Set<NodeId> QUORUM_THREE = Set.of(PEER_E, nodeId("node-f").unwrap(), nodeId("node-g").unwrap());

        @BeforeEach
        void quorumSafeNamedCluster() {
            clusterStore.seedNamed(5, CLUSTER);
            coreCountedMembers.set(QUORUM_THREE);
        }

        /// Each protected node carries exactly ONE protection: tracked only (A), alive only by raw SWIM (B), reachable
        /// only by the leader's transport (C), counted only (E), in flight only (BOOTING), and self with no evidence at
        /// all. Also present: a worker instance, and a node with no protection (DEAD). Only DEAD's instance is
        /// terminated, exactly once. Because every protection is individually load-bearing here, dropping any one of
        /// them reddens this test.
        @Test
        void activationReplay_terminatesOnlyTheUnprotectedCoreInstance() {
            Set.of(SELF, PEER_A, PEER_B, PEER_C, PEER_E, BOOTING, DEAD).forEach(id -> lifecycleManager.addInstance(id, CLUSTER, "core"));
            lifecycleManager.addInstance(WORKER, CLUSTER, "worker");
            trackedMembers.set(Set.of(PEER_A));
            swimAliveNodes.set(Set.of(PEER_B));
            transportConnectedNodes.set(Set.of(PEER_C));
            inFlightNodes.set(Set.of(BOOTING));

            ctmWithDrainGrace(GRACE).activate();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
            assertThat(lifecycleManager.lastListFilter()).as("the listing is scoped to THIS cluster's core instances")
                                                         .isEqualTo(Map.of("aether-cluster", CLUSTER, "aether-role", "core"));
        }

        /// #1543 E (v-1970 gap): a replacement still booting across a leader change is not tracked, not in flight on the NEW
        /// leader and not alive to SWIM yet, so the replay would reap it as an orphan. A live pairing protects it.
        @Test
        void activationReplay_pairedReplacementThatIsStillBooting_isNotReaped() {
            var pairings = NodeReplacementIndex.nodeReplacementIndex();

            pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                         new AetherValue.NodeReplacementValue(DEAD, "core", AetherValue.NodeReplacementPhase.JOINING, 0L));
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var paired = ctmWithDrainGrace(GRACE);

            paired.setNodeReplacements(pairings);
            paired.activate();
            assertThat(lifecycleManager.listCalls.get()).as("control: the inventory read happened").isEqualTo(1);
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("a booting paired replacement is not an orphan").isEmpty();
        }

        /// Control for the test above: the same instance under a TERMINAL pairing is an orphan and is reaped.
        @Test
        void activationReplay_replacementOfATerminalPairing_isAnOrphanAgain() {
            var pairings = NodeReplacementIndex.nodeReplacementIndex();

            pairings.put(new AetherKey.NodeReplacementKey(PEER_C),
                         new AetherValue.NodeReplacementValue(DEAD, "core", AetherValue.NodeReplacementPhase.ROLLED_BACK, 0L));
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var ended = ctmWithDrainGrace(GRACE);

            ended.setNodeReplacements(pairings);
            ended.activate();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
        }

        /// "Absent past a short grace": a node unprotected at the first read that becomes tracked before the second
        /// read is never terminated.
        @Test
        void activationReplay_nodeTrackedBeforeSecondRead_isNotTerminated() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");

            ctmWithDrainGrace(GRACE).activate();

            assertThat(lifecycleManager.listCalls.get()).as("arming: the first read ran at activation").isEqualTo(1);

            trackedMembers.set(Set.of(DEAD));
            time.until(() -> lifecycleManager.listCalls.get() >= 2, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A minority view never lists or terminates. Checked synchronously: the first read happens inside
        /// `activate()`.
        @Test
        void activationReplay_notQuorumSafe_listsAndTerminatesNothing() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            coreCountedMembers.set(Set.of(SELF, PEER_A));

            ctmWithDrainGrace(GRACE).activate();
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.listCalls.get()).isZero();
            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// Without a committed cluster name there is no safe scope, so nothing is listed.
        @Test
        void activationReplay_noClusterName_listsNothing() {
            clusterStore.seed(5);
            lifecycleManager.addInstance(DEAD, "", "core");

            ctmWithDrainGrace(GRACE).activate();

            assertThat(lifecycleManager.listCalls.get()).isZero();
        }

        /// A CTM deactivated between the two reads terminates nothing: a deposed view never reaps. The margin is
        /// four times the grace.
        @Test
        void activationReplay_deactivatedBeforeSecondRead_terminatesNothing() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var replayCtm = ctmWithDrainGrace(GRACE);

            replayCtm.activate();
            replayCtm.deactivate();
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A re-activation invalidates the first activation's pending second read, so the orphan is terminated
        /// once, by the current activation, not twice.
        @Test
        void activationReplay_reactivatedBeforeSecondRead_terminatesExactlyOnce() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var replayCtm = ctmWithDrainGrace(GRACE);

            replayCtm.activate();
            replayCtm.deactivate();
            replayCtm.activate();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
        }

        /// S2 (verify-1057-r2): the second listing is ISSUED while the activation is current but RESOLVES after
        /// `deactivate()`. The terminate re-checks the activation at resolution, so a deposed view terminates
        /// nothing. At `ff50a3274` this terminated `DEAD`.
        @Test
        void replay_secondListingResolvesAfterDeactivation_terminatesNothing() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            lifecycleManager.holdListingsAfter(1);
            var replayCtm = ctmWithDrainGrace(GRACE);

            replayCtm.activate();
            time.until(lifecycleManager::listingHeld, PATIENCE);

            assertThat(lifecycleManager.listCalls.get()).as("arming: the second read was issued while active").isEqualTo(2);

            replayCtm.deactivate();
            lifecycleManager.releaseHeldListing();
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("a listing that resolves on a deposed CTM terminates nothing")
                                                            .isEmpty();
        }

        /// Control for the held-listing fixture: released with the activation still current, the same second
        /// read terminates the orphan. Proves the hold itself does not suppress the terminate.
        @Test
        void replay_secondListingResolvesWhileStillActive_terminatesTheOrphan() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            lifecycleManager.holdListingsAfter(1);
            var replayCtm = ctmWithDrainGrace(GRACE);

            replayCtm.activate();
            time.until(lifecycleManager::listingHeld, PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: nothing terminated while the read is pending").isEmpty();

            lifecycleManager.releaseHeldListing();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
        }

        private CommunityPlacementReconciler idlePlacement() {
            return new CommunityPlacementReconciler() {
                public Promise<Unit> reconcile() { return Promise.unitPromise(); }
                public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry entry) { return Promise.unitPromise(); }
                public Promise<Boolean> onDrainCompleted(NodeId node, String operation) { return Promise.success(false); }
            };
        }

        /// D2 (owner, 2026-10-18; ruling 317923624: no unbounded per-orphan calls, a low bounded re-check rate). The periodic lifecycle
        /// sweep, source inventory reconciliation and the orphan listing alike, is stated as ONE sweep per five provisioning windows
        /// (750ms for this 150ms window), whatever the poll rate: here the poll ticks every 20ms, so a sweep per tick would run dozens of
        /// times inside the settle window. Activation replays orphans at once (one listing) and starts the interval; time moves on the
        /// injected clock.
        @Test
        void lifecycleSweep_runsOncePerFiveProvisioningWindows_notOncePerPoll() {
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(GRACE, drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            time.until(() -> lifecycleManager.listCalls.get() >= 1, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.inventoryReconciliations.get()).as("activation starts the interval; the polls that follow do not sweep").isZero();
            assertThat(lifecycleManager.listCalls.get()).as("the activation replay listed once").isEqualTo(1);

            clock.addAndGet(749);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.inventoryReconciliations.get()).as("one millisecond short of five windows").isZero();
            assertThat(lifecycleManager.listCalls.get()).isEqualTo(1);

            clock.addAndGet(1);
            time.until(() -> lifecycleManager.inventoryReconciliations.get() == 1 && lifecycleManager.listCalls.get() == 2, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.inventoryReconciliations.get()).as("the first periodic sweep, and no second until another five windows pass").isEqualTo(1);
            assertThat(lifecycleManager.listCalls.get()).isEqualTo(2);
            sweeper.deactivate();
        }

        /// Activation replays orphans at once and restarts the interval: a new leader's first periodic sweep is one interval after ITS activation,
        /// not after the previous leader's.
        @Test
        void lifecycleSweep_anActivationRestartsTheInterval() {
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(GRACE, drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            clock.addAndGet(700);
            sweeper.deactivate();
            sweeper.activate();
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            clock.addAndGet(100);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.inventoryReconciliations.get()).as("800ms after the first activation but 100ms after the second").isZero();
            sweeper.deactivate();
        }

        /// One orphan sweep at a time per activation: while a sweep's second read is outstanding, a sweep that comes due does not start
        /// another (no third listing), however many times the poll ticks.
        @Test
        void orphanSweep_oneSweepAtATimePerActivation() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            lifecycleManager.holdListingsAfter(1);
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(GRACE, drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            time.until(lifecycleManager::listingHeld, PATIENCE);
            clock.addAndGet(750);
            time.until(() -> lifecycleManager.inventoryReconciliations.get() == 1, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.listCalls.get()).as("the sweep came due while the first was outstanding and listed nothing").isEqualTo(2);
            lifecycleManager.releaseHeldListing();
            sweeper.deactivate();
        }

        /// A prior activation's sweep neither suppresses its successor nor, finishing late, clears the successor's guard.
        @Test
        void orphanSweep_aPriorActivationNeitherSuppressesNorUnguardsItsSuccessor() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            lifecycleManager.holdListingsAfter(1);
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(GRACE, drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            time.until(lifecycleManager::listingHeld, PATIENCE);
            sweeper.deactivate();
            sweeper.activate();
            time.until(() -> lifecycleManager.listCalls.get() == 3, PATIENCE);
            assertThat(lifecycleManager.listCalls.get()).as("the successor sweeps although the prior activation's sweep never finished").isEqualTo(3);

            assertThat(lifecycleManager.releaseOldestHeldListing()).as("the prior activation's second read resolves late").isTrue();
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            clock.addAndGet(750);
            time.until(() -> lifecycleManager.inventoryReconciliations.get() == 1, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.listCalls.get()).as("the successor's sweep is still outstanding: its guard was not cleared by the old one").isEqualTo(3);
            lifecycleManager.releaseHeldListing();
            sweeper.deactivate();
        }

        /// #1038 through the orphan sweep: an orphan is deleted automatically, so a disabled auto-heal holds it.
        @Test
        void orphanSweep_autoHealDisabled_terminatesNothing() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var held = ctmWithDrainGrace(GRACE);

            held.activate();
            held.setAutoHealEnabled(false, "operator hold").await().unwrap();
            time.until(() -> lifecycleManager.listCalls.get() >= 2, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("both reads ran and the orphan was found; the held deletion did not happen").isEmpty();
            held.deactivate();
        }

        /// A periodic sweep that finds an orphan acts on it: the control for the next test. The orphan appears after the activation replay has
        /// listed, so only the periodic sweep can see it.
        @Test
        void periodicOrphanSweep_terminatesAnUnmarkedOrphan() {
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(GRACE, drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            time.until(() -> lifecycleManager.listCalls.get() >= 1, PATIENCE);
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            clock.addAndGet(750);

            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
            sweeper.deactivate();
        }

        /// Ruling 317923624 (b): a marked node is revisited by the low-rate mark re-check, one attempt per interval. The periodic sweep does
        /// not start another confirmed-reap chain for it, however often it sweeps; it still reads the orphan twice.
        @Test
        void periodicOrphanSweep_skipsAnOrphanMarkedUnconfirmed() {
            var clock = new AtomicLong(1_000L);
            var sweeper = ctmWithDrainGrace(timeSpan(400).millis(), drainCommandSinkCalls::add, stubLiveness(), clock::get);

            sweeper.installCommunityPlacement(idlePlacement());
            sweeper.activate();
            time.until(() -> lifecycleManager.listCalls.get() >= 1, PATIENCE);
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            var record = (ClusterTopologyManagerRecord) sweeper;

            // The mark's own listing answered empty and never showed the instance, so the mark re-check leaves it to the operator: any terminate
            // recorded below is the sweep's.
            record.marks().asked(DEAD, record.tenure().current(), mark -> mark.listed(List.of(), false).raised());
            ((ClusterTopologyManagerRecord) sweeper).startWorkerTopologyPolling(timeSpan(20).millis());
            clock.addAndGet(2_000);

            time.until(() -> lifecycleManager.listCalls.get() >= 3, PATIENCE);
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("the sweep read the orphan twice and left it to its mark").isEmpty();
            sweeper.deactivate();
        }

        /// SF-1 (verify-1057-r3, the reviewer's probeB): the old leader abandoned and parked the reap of `DEAD`, then
        /// lost leadership — its park died with it. The new leader's own SWIM still holds `DEAD` SUSPECTED at its
        /// replay's first read, so the instance is protected and would have been forgotten until the next activation.
        /// The replay parks it instead, and the FAULTY edge that ends the suspicion window reaps it, exactly once. At
        /// `93e7dd349` the FAULTY edge re-armed nothing.
        @Test
        void replay_leadershipChangeInsideSuspicionWindow_parkedOrphanReapedAtTheFaultyEdge() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            swimAliveNodes.set(Set.of(DEAD));
            var oldLeader = ctmWithDrainGrace(GRACE);

            oldLeader.activate();
            oldLeader.onMembershipDecision(MembershipDecision.nodeRemoved(DEAD, List.of(SELF, PEER_A, PEER_B)));
            settleFor(timeSpan(600).millis());
            oldLeader.deactivate();

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: the old leader abandoned the reap").isEmpty();

            var newLeader = ctmWithDrainGrace(GRACE);

            newLeader.activate();
            time.until(() -> lifecycleManager.listCalls.get() >= 2, PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: still SUSPECTED at the new leader's reads — protected, not terminated")
                                                            .isEmpty();

            swimAliveNodes.set(Set.of());
            newLeader.onSwimFaulty(DEAD);
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
        }

        /// The replay parks ONLY a node protected by nothing but SWIM life. A node the FSM still tracks is the FSM's
        /// to depart; a FAULTY edge for it re-arms nothing here — otherwise a tracked, uncounted node would be reaped
        /// on SWIM's say-so alone.
        @Test
        void replay_trackedAndSwimAliveInstance_isNotParked() {
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            swimAliveNodes.set(Set.of(DEAD));
            trackedMembers.set(Set.of(DEAD));
            var replayCtm = ctmWithDrainGrace(GRACE);

            replayCtm.activate();
            time.until(() -> lifecycleManager.listCalls.get() >= 1, PATIENCE);

            swimAliveNodes.set(Set.of());
            replayCtm.onSwimFaulty(DEAD);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }
    }

    /// #1062 / R5 — `reapDepartedNode` re-checks liveness before an irreversible terminate. A DEAD verdict on a node
    /// that still shows independent evidence of life is DEFERRED, with bounded re-checks every
    /// `provisioningTimeout / 12`; a genuinely departed node is reaped at once, exactly once.
    @Nested
    class DepartedReapLivenessRecheck {
        private static final TimeSpan SLOW_GRACE = timeSpan(1200).millis();
        private static final TimeSpan FAST_GRACE = timeSpan(150).millis();

        private ClusterTopologyManager activeCtm(TimeSpan grace) {
            var reaper = ctmWithDrainGrace(grace);

            reaper.activate();

            return reaper;
        }

        private static MembershipDecision removedD() {
            return MembershipDecision.nodeRemoved(PEER_D, List.of(SELF, PEER_A, PEER_B));
        }

        /// The #1062 acceptance: a DEAD verdict while the leader's transport is still connected is not terminated
        /// within the deferral, then terminated exactly once after the connection drops.
        @Test
        void nodeRemoved_transportStillConnected_deferred_thenReapedOnceWhenLinkDrops() {
            transportConnectedNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());

            assertThat(lifecycleManager.terminatedNodeIds()).as("a node the leader still reaches is not reaped on a DEAD verdict")
                                                            .isEmpty();

            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("still deferred across several re-checks").isEmpty();

            transportConnectedNodes.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// Raw SWIM life defers the reap the same way.
        @Test
        void nodeRemoved_swimStillAlive_deferred_thenReapedWhenSwimGivesUp() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());
            settleFor(timeSpan(250).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();

            swimAliveNodes.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);
        }

        /// A counted membership defers the reap the same way.
        @Test
        void nodeRemoved_stillCounted_deferred_thenReapedWhenUncounted() {
            coreCountedMembers.set(Set.of(PEER_D));
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());
            settleFor(timeSpan(250).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();

            coreCountedMembers.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);
        }

        @Test
        void disabledAutoHealHoldsDepartedDeletion() {
            var reaper = activeCtm(SLOW_GRACE);
            reaper.setAutoHealEnabled(false, "operator hold").await().unwrap();
            reaper.onMembershipDecision(removedD());
            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A genuinely departed node — no evidence of life — is reaped at once, with no added delay, and once.
        @Test
        void nodeRemoved_genuinelyDeparted_reapedImmediatelyOnce() {
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// Bounded: a node still live after every re-check is never terminated. Margin: the 12 re-checks span the
        /// 150ms grace; the test waits four times that.
        @Test
        void nodeRemoved_liveThroughoutDeferral_isNeverTerminated() {
            transportConnectedNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();

            var readsAfterBound = transportReads.get();

            settleFor(timeSpan(300).millis());

            assertThat(transportReads.get()).as("the re-checks stop once exhausted; the deferral is bounded")
                                            .isEqualTo(readsAfterBound);
        }

        /// A CTM deactivated during the deferral drops the reap — a deposed view never reaps — even once the
        /// evidence of life clears.
        @Test
        void nodeRemoved_deactivatedDuringDeferral_reapDropped() {
            transportConnectedNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());
            reaper.deactivate();
            transportConnectedNodes.set(Set.of());
            settleFor(timeSpan(400).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// N2 (verify-1057-r2): a deferral started under one activation does not survive deactivate→activate. The
        /// stale chain drops out at its next re-check even though the CTM is active again; the new activation's
        /// replay owns the instance (here it lists nothing — the cluster is unnamed). At `ff50a3274` the stale chain
        /// terminated `PEER_D` once the evidence cleared.
        @Test
        void nodeRemoved_reactivatedDuringDeferral_staleDeferralDropped() {
            transportConnectedNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(SLOW_GRACE);

            reaper.onMembershipDecision(removedD());
            reaper.deactivate();
            reaper.activate();
            transportConnectedNodes.set(Set.of());
            settleFor(timeSpan(400).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// Waits until the reap of `PEER_D` has been ABANDONED: the re-checks stop reading the evidence. Margin: the
        /// 12 re-checks span the 150ms grace; the wait is four times that, then a quiet interval twice the grace.
        private void awaitAbandoned() {
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: still live at every re-check, never terminated")
                                                            .isEmpty();

            var readsAfterBound = swimReads.get();

            settleFor(timeSpan(300).millis());

            assertThat(swimReads.get()).as("arming: the re-checks have stopped — the reap is ABANDONED, not deferred")
                                       .isEqualTo(readsAfterBound);
        }

        /// S1 (verify-1057-r2): SWIM's suspicion window is LHM-scaled and can outlast both the 60s grace and the
        /// whole re-check budget, so a dead node can still read SUSPECTED when the last re-check runs. The reap is
        /// abandoned — and re-armed by the FAULTY edge that ends the window. Terminated exactly once. At `ff50a3274`
        /// nothing retried and the instance stayed billed until an unrelated leadership change.
        @Test
        void nodeRemoved_swimSuspectedPastEveryRecheck_reapedOnceWhenSwimReportsFaulty() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            awaitAbandoned();

            swimAliveNodes.set(Set.of());
            reaper.onSwimFaulty(PEER_D);
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// The control (72e179cfe: "not live" needs POSITIVE evidence): a node SWIM keeps reporting SUSPECTED, with no
        /// FAULTY edge ever, is never terminated — the abandoned reap stays parked.
        @Test
        void nodeRemoved_swimSuspectedForever_isNeverTerminated() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            awaitAbandoned();
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// FAULTY re-arms only a reap that was abandoned. A FAULTY edge for a node whose reap was never abandoned — a
        /// live member SWIM condemns and later refutes — reads no evidence and terminates nothing; its death, if
        /// real, arrives as `NodeRemoved`.
        @Test
        void swimFaulty_forANodeWhoseReapWasNeverAbandoned_terminatesNothing() {
            var reaper = activeCtm(FAST_GRACE);
            var readsBefore = swimReads.get() + transportReads.get();

            reaper.onSwimFaulty(PEER_D);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
            assertThat(swimReads.get() + transportReads.get()).as("no reap chain was started").isEqualTo(readsBefore);
        }

        /// The re-armed reap is still evidence-gated: FAULTY with the leader's transport link still up defers, and
        /// the terminate follows the link dropping — never the FAULTY edge alone.
        @Test
        void swimFaulty_reArmedReap_stillDefersWhileTransportConnected() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            awaitAbandoned();

            swimAliveNodes.set(Set.of());
            transportConnectedNodes.set(Set.of(PEER_D));
            reaper.onSwimFaulty(PEER_D);
            settleFor(timeSpan(100).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("FAULTY alone, link still up: deferred").isEmpty();

            transportConnectedNodes.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }

        /// A parked reap dies with its activation: after deactivate→activate the FAULTY edge re-arms nothing, because
        /// the new activation's replay owns the instance (here it lists nothing — the cluster is unnamed).
        @Test
        void swimFaulty_afterReactivation_doesNotReviveTheAbandonedReap() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            awaitAbandoned();

            reaper.deactivate();
            reaper.activate();
            swimAliveNodes.set(Set.of());
            reaper.onSwimFaulty(PEER_D);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// NIT-1 (verify-1057-r3): a rejoin under the same id ends the parked episode. The new incarnation's death
        /// arrives as its own `NodeRemoved`; the stale park must not run a second chain beside it.
        @Test
        void nodeJoined_clearsTheParkedReap_faultyAfterRejoinReArmsNothing() {
            swimAliveNodes.set(Set.of(PEER_D));
            var reaper = activeCtm(FAST_GRACE);

            reaper.onMembershipDecision(removedD());
            awaitAbandoned();

            reaper.onMembershipDecision(MembershipDecision.nodeJoined(PEER_D, List.of(SELF, PEER_A, PEER_B, PEER_D)));
            swimAliveNodes.set(Set.of());
            reaper.onSwimFaulty(PEER_D);
            settleFor(timeSpan(300).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// NIT-4 (verify-1057-r3): the activation epoch is bumped FIRST in `activate()`. A `NodeRemoved` delivered
        /// while `activate()` is still running (here through the lifecycle manager's `resetProvisionerState`, which
        /// `activate()` calls synchronously) starts a deferral under the NEW epoch, so it survives and reaps once the
        /// evidence clears. With the bump inside `scheduleActivationReplay` the chain carries the old epoch and is
        /// dropped at its first re-check.
        @Test
        void nodeRemoved_deliveredInsideActivate_deferralBelongsToThatActivation() {
            transportConnectedNodes.set(Set.of(PEER_D));
            var reaper = ctmWithDrainGrace(SLOW_GRACE);

            lifecycleManager.onResetProvisionerState(() -> reaper.onMembershipDecision(removedD()));
            reaper.activate();
            lifecycleManager.onResetProvisionerState(() -> {});

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: deferred on the live link").isEmpty();

            transportConnectedNodes.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(PEER_D), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(PEER_D);
        }
    }

    /// #1804 — a reap the retirement check refuses is neither silent nor final. Production reached this with a
    /// departing core still an installed voter at its first reap (refused), after which nothing re-armed the reap
    /// once it was voted out, so its VM kept running and billing. The retirement verdict here is a mutable voter
    /// set, the real shape of that refusal, and WARNs are read from the production logger rather than fed to it.
    @Nested
    class RefusedReapRetry {
        private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
        private static final TimeSpan GRACE = timeSpan(100).millis();
        /// Twelve re-check intervals of the 5 ms grace [#markedAfterRefusals] uses (five graces each).
        private static final TimeSpan RECHECKS = timeSpan(300).millis();
        private static final NodeId DEAD = nodeId("node-dead").unwrap();
        private static final List<NodeId> REMAINING = List.of(SELF, PEER_A, PEER_B, PEER_C, PEER_E);
        private final AtomicReference<Set<NodeId>> voters = new AtomicReference<>(Set.of());
        /// Every CTM a test activates is deactivated afterwards: a refused-reap chain outlives its test otherwise and
        /// logs into the next test's appender, which reads the shared logger.
        private final List<ClusterTopologyManager> activated = new CopyOnWriteArrayList<>();
        private LogCapture appender;

        @BeforeEach
        void attachAppender() {
            appender = LogCapture.capture(LOGGER_NAME, Level.WARN, false);
        }

        @AfterEach
        void detachAppender() {
            activated.forEach(ClusterTopologyManager::deactivate);
            appender.close();
        }

        private ClusterTopologyManager voterAwareCtm(TimeSpan grace) {
            var manager = ctmWithDrainGrace(grace);

            manager.setRetirementRefusal(node -> voters.get().contains(node)
                                                 ? Option.some("still an installed voter")
                                                 : Option.none());
            activated.add(manager);

            return manager;
        }

        private void removed(ClusterTopologyManager manager, NodeId node) {
            manager.onMembershipDecision(MembershipDecision.nodeRemoved(node, REMAINING));
        }

        /// The defect: refused while voting, never retried. Both arms of the same node inside one run: the refusal
        /// provably held while it voted (nothing terminated across several ticks), and it is terminated, exactly
        /// once, after being voted out.
        @Test
        void nodeRemoved_refusedWhileVoter_isTerminatedOnceVotedOut() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: still a voter, so the reap is refused")
                                                            .isEmpty();

            voters.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("terminated once voted out, and only once")
                                                            .containsExactly(DEAD);
        }

        /// #1038 on the parked-retry path: auto-heal is disabled AFTER the refusal was parked, and the node is voted out. The retry is an automatic
        /// deletion, so it deletes nothing.
        @Test
        void parkedRefusedReap_autoHealDisabledAfterTheRefusal_deletesNothingOnRetry() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            settleFor(timeSpan(250).millis());
            manager.setAutoHealEnabled(false, "operator hold").await().unwrap();
            voters.set(Set.of());
            settleFor(timeSpan(600).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).as("voted out, retried, but auto-heal is disabled").isEmpty();
        }

        /// The hold is not a drop: the retry that finds auto-heal disabled parks the reap, and the next SWIM FAULTY for the node re-arms it once
        /// auto-heal is back. Without the parking, the FAULTY edge finds nothing to re-arm and the node is deleted only by the periodic sweep.
        @Test
        void parkedRefusedReap_heldByDisabledAutoHeal_isRearmedByTheNextSwimFaulty() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            settleFor(timeSpan(250).millis());
            manager.setAutoHealEnabled(false, "operator hold").await().unwrap();
            voters.set(Set.of());
            time.until(() -> appender.messages().stream().anyMatch(msg -> msg.contains("held")), PATIENCE);
            manager.setAutoHealEnabled(true, "operator resume").await().unwrap();
            manager.onSwimFaulty(DEAD);

            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
        }

        @Test
        void nodeRemoved_refusal_isLoggedAtWarnWithTheReason() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);

            assertThat(appender.messages()).as("the refusal names the node, that it was refused, and why")
                                                .anyMatch(msg -> msg.contains(DEAD.id())
                                                                 && msg.contains("REFUSED")
                                                                 && msg.contains("still an installed voter"));
        }

        /// Control: a node that stays a voter is never terminated, however many retries pass.
        @Test
        void nodeRemoved_currentVoter_isNeverTerminated() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            settleFor(timeSpan(900).millis());

            assertThat(appender.messages()).as("arming: the retries ran and re-read the verdict")
                                                .anyMatch(msg -> msg.contains("still REFUSED"));
            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A retry belongs to the tenure that parked the refusal. Once that tenure ended, its tick asks nothing, writes
        /// nothing, provisions nothing and arms no further tick, while the same kind of chain in a running tenure
        /// terminates its node. Both managers are built here, so no chain left by another test takes part.
        @Test
        void refusedRetry_ofAnEndedTenure_doesNothing_whileARunningTenuresRetryActs() {
            var second = nodeId("node-second").unwrap();
            var consults = new AtomicInteger();
            var writes = new AtomicInteger();
            var ended = voterAwareCtm(GRACE);
            var running = voterAwareCtm(GRACE);

            ended.setRetirementRefusal(node -> {
                consults.incrementAndGet();

                return voters.get().contains(node)
                       ? Option.some("still an installed voter")
                       : Option.none();
            });
            ended.setHierarchyStateWriter(countingWriter(writes));
            voters.set(Set.of(DEAD, second));
            ended.activate();
            running.activate();
            removed(ended, DEAD);
            removed(running, second);
            settleFor(timeSpan(250).millis());
            assertThat(consults.get()).as("arming: the chain of the tenure to be ended ticked").isGreaterThan(1);

            ended.deactivate();
            var consultsAtEnd = consults.get();
            var writesAtEnd = writes.get();
            var provisionsAtEnd = lifecycleManager.provisionCount.get();

            settleFor(timeSpan(450).millis());
            voters.set(Set.of());
            settleFor(timeSpan(450).millis());

            assertThat(consults.get()).as("no tick after the first of an ended tenure asks again").isEqualTo(consultsAtEnd);
            assertThat(writes.get()).as("an ended tenure writes nothing").isEqualTo(writesAtEnd);
            assertThat(lifecycleManager.provisionCount.get()).as("nothing is provisioned").isEqualTo(provisionsAtEnd);
            assertThat(lifecycleManager.terminatedNodeIds()).as("only the running tenure's retry terminates")
                                                            .containsExactly(second);
        }

        private HierarchyStateWriter countingWriter(AtomicInteger writes) {
            return HierarchyStateWriter.hierarchyStateWriter(
                () -> Option.some(new org.pragmatica.cluster.state.kvstore.LeaderValue(SELF, 1)),
                key -> key instanceof AutoHealStateKey ? clusterStore.autoHealState().map(value -> (AetherValue) value)
                    : clusterStore.current().map(value -> (AetherValue) value),
                command -> {
                    writes.incrementAndGet();

                    return clusterStore.apply(command);
                });
        }

        /// Control: a refused reap whose node shows life while the chain waits is dropped, not executed — even once
        /// the node is later voted out, a live node is never terminated.
        @Test
        void nodeRemoved_refusedThenShowsLife_isNeverTerminated() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            swimAliveNodes.set(Set.of(DEAD));
            time.until(() -> appender.messages().stream().anyMatch(msg -> msg.contains("stopped")), PATIENCE);
            voters.set(Set.of());
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// The retry is bounded: a node that stays refused ends in an operator warning that names the reason. The re-check of that warning goes on
        /// asking (C-4284-RECHECK 4a): while the refusal stands it neither lists nor terminates the instance.
        @Test
        void nodeRemoved_neverRetirable_givesUpWithAWarn() {
            var warnings = new RecordedWarnings();
            var consults = new AtomicInteger();
            var manager = markedAfterRefusals(warnings, consults);
            var consultsAtTheMark = consults.get();

            settleFor(RECHECKS);

            assertThat(consults.get()).as("arming: the re-checks ran and asked the refusal again").isGreaterThan(consultsAtTheMark + 1);
            assertThat(lifecycleManager.terminatedNodeIds()).as("refused: nothing is terminated").isEmpty();
            assertThat(lifecycleManager.reapListings.get()).as("refused: the instance is not even listed").isZero();
            assertThat(unconfirmedWarnings(warnings)).as("one warning, and it names the reason")
                                                     .singleElement()
                                                     .asString()
                                                     .contains("still an installed voter");
            assertThat(warningOpen(manager)).as("the warning stands").isTrue();
        }

        /// C-4284-RECHECK 4b: the refusal is asked anew at every re-check. Once it is lifted, the instance listed and the node not protected, the
        /// re-check terminates it once and closes the warning.
        @Test
        void markedAfterRefusals_votedOut_theRecheckTerminatesOnceAndClosesTheWarning() {
            var warnings = new RecordedWarnings();
            var manager = markedAfterRefusals(warnings, new AtomicInteger());

            voters.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
            settleFor(RECHECKS);

            assertThat(lifecycleManager.terminatedNodeIds()).as("terminated once voted out, and only once").containsExactly(DEAD);
            assertThat(warningOpen(manager)).as("the warning is closed").isFalse();
            assertThat(clusterStore.marks()).as("the committed mark is deleted").isEmpty();
            assertThat(warnings.delivered()).as("the recovery is announced once")
                                            .filteredOn(event -> event.code() == OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED)
                                            .hasSize(1);
        }

        /// C-4284-RECHECK 4c: with auto-heal disabled the lifted refusal is not a permission: the re-check is held before it lists, and goes on
        /// once auto-heal is enabled again.
        @Test
        void markedAfterRefusals_votedOutWithAutoHealDisabled_theRecheckIsHeld() {
            var warnings = new RecordedWarnings();
            var manager = markedAfterRefusals(warnings, new AtomicInteger());

            manager.setAutoHealEnabled(false, "operator hold").await().unwrap();
            voters.set(Set.of());
            settleFor(RECHECKS);

            assertThat(lifecycleManager.terminatedNodeIds()).as("held: nothing is terminated").isEmpty();
            assertThat(lifecycleManager.reapListings.get()).as("held: the instance is not listed").isZero();
            assertThat(warnings.delivered()).as("the hold is announced")
                                            .anyMatch(event -> event.code() == OperatorWarningCode.INSTANCE_REAP_HELD);
            assertThat(warningOpen(manager)).as("the warning stands while held").isTrue();

            manager.setAutoHealEnabled(true, "operator resume").await().unwrap();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
        }

        /// C-4284-RECHECK 3: the re-check protects what the refused-reap chain protects. A marked node that is only TRACKED (no life, not counted)
        /// is not terminated by a re-check, and is once it is no longer tracked.
        @Test
        void markedNode_tracked_isNotTerminatedByARecheck() {
            assertProtectedFromTheRecheck(() -> trackedMembers.set(Set.of(DEAD)), () -> trackedMembers.set(Set.of()));
        }

        /// The same for a replacement still in flight under the marked id.
        @Test
        void markedNode_inFlight_isNotTerminatedByARecheck() {
            assertProtectedFromTheRecheck(() -> inFlightNodes.set(Set.of(DEAD)), () -> inFlightNodes.set(Set.of()));
        }

        private void assertProtectedFromTheRecheck(Runnable protect, Runnable release) {
            markedAfterRefusals(new RecordedWarnings(), new AtomicInteger());
            protect.run();
            voters.set(Set.of());
            settleFor(RECHECKS);

            assertThat(lifecycleManager.terminatedNodeIds()).as("protected: nothing is terminated").isEmpty();
            assertThat(lifecycleManager.reapListings.get()).as("protected: the instance is not listed").isZero();

            release.run();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
        }

        /// The protection is asked again when the listing is answered: a node that became protected while it was in flight, without a join the
        /// ticket would catch, is not terminated on the older verdict.
        @Test
        void markedNode_trackedWhileTheRecheckLists_isNotTerminated() {
            assertStoppedAfterTheListing(() -> trackedMembers.set(Set.of(DEAD)), () -> trackedMembers.set(Set.of()));
        }

        @Test
        void markedNode_inFlightWhileTheRecheckLists_isNotTerminated() {
            assertStoppedAfterTheListing(() -> inFlightNodes.set(Set.of(DEAD)), () -> inFlightNodes.set(Set.of()));
        }

        @Test
        void markedNode_showsLifeWhileTheRecheckLists_isNotTerminated() {
            assertStoppedAfterTheListing(() -> swimAliveNodes.set(Set.of(DEAD)), () -> swimAliveNodes.set(Set.of()));
        }

        @Test
        void markedNode_refusedWhileTheRecheckLists_isNotTerminated() {
            assertStoppedAfterTheListing(() -> voters.set(Set.of(DEAD)), () -> voters.set(Set.of()));
        }

        private void assertStoppedAfterTheListing(Runnable duringTheListing, Runnable release) {
            var warnings = new RecordedWarnings();
            var manager = markedAfterRefusals(warnings, new AtomicInteger());

            lifecycleManager.onNextReapListing(duringTheListing);
            voters.set(Set.of());
            settleFor(RECHECKS);

            assertThat(lifecycleManager.terminatedNodeIds()).as("the verdict changed while the listing was in flight").isEmpty();
            assertThat(lifecycleManager.reapListings.get()).as("arming: one re-check listed, the later ones were stopped before it").isEqualTo(1);
            assertThat(warningOpen(manager)).as("the warning stands").isTrue();
            assertThat(unconfirmedWarnings(warnings)).as("the stopped re-check does not warn again").hasSize(1);

            release.run();
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);
        }

        /// DEAD was refused until the chain gave up, so it is marked unconfirmed and only the re-check is left to act on it.
        private ClusterTopologyManager markedAfterRefusals(RecordedWarnings warnings, AtomicInteger consults) {
            var manager = voterAwareCtm(timeSpan(5).millis());

            manager.setRetirementRefusal(node -> {
                consults.incrementAndGet();

                return voters.get().contains(node)
                       ? Option.some("still an installed voter")
                       : Option.none();
            });
            manager.setOperatorWarningSink(warnings.sink());
            manager.setUnconfirmedMarks(clusterStore::marks);
            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            time.until(() -> !unconfirmedWarnings(warnings).isEmpty() && clusterStore.marks().containsKey(DEAD), timeSpan(10).seconds());

            return manager;
        }

        private List<String> unconfirmedWarnings(RecordedWarnings warnings) {
            return warnings.delivered()
                           .stream()
                           .filter(event -> event.code() == OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED)
                           .map(OperatorWarning::message)
                           .toList();
        }

        private boolean warningOpen(ClusterTopologyManager manager) {
            return ((ClusterTopologyManagerRecord) manager).marks().read(DEAD).warningOpen();
        }

        /// A node that is only TRACKED (not live, not counted) when the chain ticks is protected exactly as the
        /// replay protects it, and is never terminated, even once voted out. Both protections are separate tests so
        /// each is load-bearing.
        @Test
        void nodeRemoved_refusedThenTracked_isNeverTerminated() {
            assertProtectedAfterRefusal(() -> trackedMembers.set(Set.of(DEAD)));
        }

        @Test
        void nodeRemoved_refusedThenInFlight_isNeverTerminated() {
            assertProtectedAfterRefusal(() -> inFlightNodes.set(Set.of(DEAD)));
        }

        private void assertProtectedAfterRefusal(Runnable protect) {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            protect.run();
            time.until(() -> appender.messages().stream().anyMatch(msg -> msg.contains("stopped")), PATIENCE);
            voters.set(Set.of());
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A chain does not outlive its activation: deactivated, its next tick terminates nothing even though the
        /// verdict has cleared. The successor's replay owns the instance.
        @Test
        void nodeRemoved_chainStopsWhenCtmDeactivates() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            manager.deactivate();
            voters.set(Set.of());
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// A chain of an earlier activation is dropped even after the same CTM is activated again: the new
        /// activation's own refusal path (here, none was raised) owns the node.
        @Test
        void nodeRemoved_chainOfEarlierActivationIsDroppedAfterReactivation() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            manager.deactivate();
            manager.activate();
            voters.set(Set.of());
            settleFor(timeSpan(450).millis());

            assertThat(lifecycleManager.terminatedNodeIds()).isEmpty();
        }

        /// Two refusals of one node within one activation, half a window apart, start ONE chain. A second chain would
        /// tick half a window out of step with the first, and each would log the same "retries left" figure.
        @Test
        void nodeRemoved_refusedTwiceInOneActivation_runsOneChain() {
            var manager = voterAwareCtm(GRACE);

            voters.set(Set.of(DEAD));
            manager.activate();
            removed(manager, DEAD);
            settleFor(timeSpan(50).millis());
            removed(manager, DEAD);
            settleFor(timeSpan(650).millis());

            var ticks = appender.messages().stream()
                                .filter(msg -> msg.contains("still REFUSED"))
                                .toList();

            assertThat(ticks).as("arming: the chain ticked").hasSizeGreaterThan(2);
            assertThat(ticks).as("one chain logs each retries-left figure once").doesNotHaveDuplicates();
        }

        /// A provider failure at terminate is visible at WARN with the provider's error and is RETRIED (#2062: no longer log-and-drop).
        @Test
        void terminateFailure_isLoggedAtWarnWithTheProviderError() {
            var manager = voterAwareCtm(GRACE);

            lifecycleManager.failTerminates();
            manager.activate();
            removed(manager, DEAD);

            assertThat(appender.messages()).anyMatch(msg -> msg.contains(DEAD.id())
                                                                 && msg.contains("not confirmed")
                                                                 && msg.contains("retries left")
                                                                 && msg.contains("stub provider refused terminate"));
        }

        /// The new-leader shape: the activation replay selects an untracked, labelled instance of this cluster, the
        /// first verdict refuses it (a voter), and it is terminated once the verdict clears.
        @Test
        void activationReplay_untrackedLabelledInstance_refusedThenRetirable_isTerminated() {
            clusterStore.seedNamed(5, CLUSTER);
            coreCountedMembers.set(Set.of(PEER_E, nodeId("node-f").unwrap(), nodeId("node-g").unwrap()));
            lifecycleManager.addInstance(DEAD, CLUSTER, "core");
            voters.set(Set.of(DEAD));

            voterAwareCtm(GRACE).activate();
            time.until(() -> appender.messages().stream().anyMatch(msg -> msg.contains("REFUSED")), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).as("arming: refused while it is a voter")
                                                            .isEmpty();

            voters.set(Set.of());
            time.until(() -> lifecycleManager.terminatedNodeIds().contains(DEAD), PATIENCE);

            assertThat(lifecycleManager.terminatedNodeIds()).containsExactly(DEAD);
        }
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();
        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});
        return router;
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        private final AtomicReference<Option<MembershipView>> view = new AtomicReference<>(Option.none());
        private final AtomicLong term = new AtomicLong(0L);

        @Override public Option<MembershipView> currentMembershipView() {
            return view.get();
        }

        @Override public long observedRabiaTerm() {
            return term.get();
        }

        /// #678 test hook — latches a snapshot whose `coreMemberIds()` is exactly the given set,
        /// simulating the production `PresenceGenerationSnapshotSource` wiring where that set is
        /// `MembershipFsm.coreObservedMembers` (discovered peers narrowed to observed reachability).
        void setCoreMembers(Set<NodeId> coreMemberIds) {
            view.set(Option.some(new FixedMembershipView(coreMemberIds)));
        }
    }

    private record FixedMembershipView(Set<NodeId> coreMemberIds) implements MembershipView {
        @Override public Set<NodeId> onDutyMemberIds() {
            return coreMemberIds;
        }

        @Override public int healthyOnDutyCount() {
            return coreMemberIds.size();
        }

        @Override public int desiredCoreSize() {
            return coreMemberIds.size();
        }
    }

    private static final class RecordingClusterStore {
        private final AtomicReference<Option<ClusterConfigValue>> current = new AtomicReference<>(Option.none());
        private final AtomicReference<Option<AutoHealStateValue>> autoHealState = new AtomicReference<>(Option.none());
        private final ConcurrentHashMap<ProvisioningSlotKey, ProvisioningSlotValue> slotKv = new ConcurrentHashMap<>();
        /// The committed unconfirmed-termination marks. A stored mark the reader does not list counts as cleared and is not re-checked (#4363), so a
        /// test of the re-check wires [#marks] as the reader.
        private final ConcurrentHashMap<NodeId, AetherValue.UnconfirmedTerminationValue> marks = new ConcurrentHashMap<>();

        Map<NodeId, AetherValue.UnconfirmedTerminationValue> marks() {
            return Map.copyOf(marks);
        }

        void seed(int coreCount) {
            current.set(Option.some(new ClusterConfigValue(Option.none(), "", "1.0.0", coreTopology(coreCount), 3, 9, "test",
                                                           current.get().map(ClusterConfigValue::configVersion).or(0L) + 1L,
                                                           System.currentTimeMillis())));
        }

        /// #1050 R4 — the activation replay scopes its listing by the committed cluster name, so its tests need one.
        void seedNamed(int coreCount, String clusterName) {
            current.set(Option.some(new ClusterConfigValue(Option.none(), clusterName, "1.0.0", coreTopology(coreCount), 3, 9, "test",
                                                           current.get().map(ClusterConfigValue::configVersion).or(0L) + 1L,
                                                           System.currentTimeMillis())));
        }

        Option<ClusterConfigValue> current() {
            return current.get();
        }

        Option<AutoHealStateValue> autoHealState() {
            return autoHealState.get();
        }

        long currentVersion() {
            return current.get().map(ClusterConfigValue::configVersion).or(0L);
        }

        Map<ProvisioningSlotKey, ProvisioningSlotValue> slots() {
            return new LinkedHashMap<>(slotKv);
        }

        Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
            var outcomes = new java.util.ArrayList<Object>();
            for (var command : commands) {
                if (command instanceof KVCommand.LeaderTransaction<?, ?> transaction) {
                    transaction.mutations().forEach(mutation -> mutation.replacement().onPresent(value ->
                        applyOne(new KVCommand.Put<>((AetherKey) mutation.key(), value))).onEmpty(() -> removeMark(mutation.key())));
                    outcomes.add(new KVCommand.TransactionResult(transaction.transactionId(), true));
                } else { applyOne(command); }
            }
            return Promise.success(outcomes);
        }

        private void applyOne(KVCommand<AetherKey> command) {
            switch (command) {
                case KVCommand.Put<AetherKey, ?> put -> applyPut(put);
                case KVCommand.Remove<AetherKey> remove -> applyRemove(remove);
                default -> {}
            }
        }

        private void applyPut(KVCommand.Put<AetherKey, ?> put) {
            if (put.key() instanceof ProvisioningSlotKey psk && put.value() instanceof ProvisioningSlotValue psv) {
                slotKv.put(psk, psv);
            } else if (put.key() instanceof ClusterConfigKey && put.value() instanceof ClusterConfigValue cv) {
                current.set(Option.some(cv));
            } else if (put.key() instanceof AutoHealStateKey && put.value() instanceof AutoHealStateValue ahv) {
                autoHealState.set(Option.some(ahv));
            } else if (put.key() instanceof AetherKey.UnconfirmedTerminationKey utk && put.value() instanceof AetherValue.UnconfirmedTerminationValue mark) {
                marks.put(utk.nodeId(), mark);
            }
        }

        private void removeMark(Object key) {
            if (key instanceof AetherKey.UnconfirmedTerminationKey utk) {marks.remove(utk.nodeId());}
        }

        private void applyRemove(KVCommand.Remove<AetherKey> remove) {
            if (remove.key() instanceof ProvisioningSlotKey psk) {slotKv.remove(psk);}
            removeMark(remove.key());
        }
    }

    private static final class RecordingLifecycleManager implements NodeLifecycleManager {
        private final ReapInventory reapInventory = new ReapInventory();

        final AtomicInteger provisionCount = new AtomicInteger();
        final AtomicInteger terminateCount = new AtomicInteger();
        final AtomicInteger terminateAttempts = new AtomicInteger();
        private final CopyOnWriteArrayList<NodeId> terminatedIds = new CopyOnWriteArrayList<>();
        private final AtomicReference<ProvisionSpec> lastSpec = new AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean failProvision = new java.util.concurrent.atomic.AtomicBoolean(false);
        private boolean deferProvision;
        private org.pragmatica.lang.Cause deferCause = CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE;
        private volatile org.pragmatica.utility.warning.OperatorWarningSink warningSink;

        @Override public Unit setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
            warningSink = sink;
            return Unit.unit();
        }
        /// #3626: the cause every re-admission fails with; none admits it (the interface default).
        private final AtomicReference<Option<org.pragmatica.lang.Cause>> readmissionFailure = new AtomicReference<>(Option.none());

        void failReadmission(org.pragmatica.lang.Cause cause) {
            readmissionFailure.set(Option.some(cause));
        }

        @Override public Promise<Unit> readmitExternal(NodeId nodeId) {
            return readmissionFailure.get()
                                     .map(cause -> cause.<Unit>promise())
                                     .or(Promise::unitPromise);
        }
        /// #1050 R4 — the labelled provider inventory the activation replay lists. `terminateNode` removes from it.
        private final ConcurrentHashMap<NodeId, InstanceInfo> inventory = new ConcurrentHashMap<>();
        final AtomicInteger listCalls = new AtomicInteger();
        final AtomicInteger inventoryReconciliations = new AtomicInteger();
        private final AtomicReference<Map<String, String>> lastListFilter = new AtomicReference<>(Map.of());
        /// S2 (verify-1057-r2): listings after the `holdListingsAfter` count stay PENDING until released, so a test
        /// can change the CTM's state between a listing being issued and its resolution — the provider latency window.
        private final AtomicInteger holdListingsAfter = new AtomicInteger(Integer.MAX_VALUE);
        private record HeldListing(Promise<List<InstanceInfo>> promise, Map<String, String> filter) {}

        private final java.util.concurrent.ConcurrentLinkedQueue<HeldListing> heldListings = new java.util.concurrent.ConcurrentLinkedQueue<>();

        void holdListingsAfter(int completedListings) {
            holdListingsAfter.set(completedListings);
        }

        /// NIT-4 (verify-1057-r3): `resetProvisionerState` is called synchronously INSIDE `activate()`, after the CTM
        /// is active and before its replay is scheduled — the only seam through which a test can deliver a
        /// membership decision at that instant.
        private final AtomicReference<Runnable> onResetProvisionerState = new AtomicReference<>(() -> {});

        void onResetProvisionerState(Runnable hook) {
            onResetProvisionerState.set(hook);
        }

        @Override public void resetProvisionerState(Option<ClusterName> clusterName) {
            onResetProvisionerState.get().run();
        }

        boolean listingHeld() {
            return !heldListings.isEmpty();
        }

        /// Resolves every held listing with the inventory as it stands NOW.
        void releaseHeldListing() {
            while (releaseOldestHeldListing()) {
                // each iteration resolves one held listing
            }
        }

        /// Resolves the oldest held listing only; false when none was held.
        boolean releaseOldestHeldListing() {
            var held = heldListings.poll();

            if (held == null) {
                return false;
            }
            held.promise().succeed(matching(held.filter()));

            return true;
        }

        private List<InstanceInfo> matching(Map<String, String> tagFilter) {
            return inventory.values()
                            .stream()
                            .filter(instance -> instance.tags().entrySet().containsAll(tagFilter.entrySet()))
                            .toList();
        }

        void addInstance(NodeId nodeId, String cluster, String role) {
            inventory.put(nodeId,
                          InstanceInfo.instanceInfo(InstanceId.instanceId("i-" + nodeId.id()).unwrap(),
                                                    InstanceStatus.RUNNING,
                                                    List.of("127.0.0.1"),
                                                    InstanceType.ON_DEMAND,
                                                    Map.of("aether-cluster", cluster, "aether-role", role),
                                                    Option.some(nodeId.id()))
                                      .unwrap());
        }

        Map<String, String> lastListFilter() {
            return lastListFilter.get();
        }

        List<NodeId> terminatedNodeIds() {
            return List.copyOf(terminatedIds);
        }

        ProvisionSpec lastSpec() {
            return lastSpec.get();
        }

        void failProvisions() {
            failProvision.set(true);
        }

        /// The committed placement the lifecycle reports for a node (a test double of the capacity ledger); empty for an unlisted node.
        private final ConcurrentHashMap<NodeId, org.pragmatica.aether.environment.SourceName> committedSources = new ConcurrentHashMap<>();

        @Override public Option<org.pragmatica.aether.environment.SourceName> committedSourceOf(NodeId nodeId) {
            return Option.option(committedSources.get(nodeId));
        }

        private volatile org.pragmatica.lang.Cause provisionFailure = org.pragmatica.lang.utils.Causes.cause("stub provision failure");

        void failProvisionsWith(org.pragmatica.lang.Cause cause) {
            provisionFailure = cause;
            failProvision.set(true);
        }

        private final java.util.concurrent.atomic.AtomicBoolean failTerminates = new java.util.concurrent.atomic.AtomicBoolean(false);

        void failTerminates() {
            failTerminates.set(true);
        }

        void allowProvisions() {
            failProvision.set(false);
        }

        @Override public Promise<ActionResult> executeAction(NodeAction action) {
            return Promise.success(new ActionResult.NodeStarted(InstanceInfo.instanceInfo(InstanceId.instanceId("stub").unwrap(),
                                                                                          InstanceStatus.RUNNING,
                                                                                          List.of("127.0.0.1"),
                                                                                          InstanceType.ON_DEMAND).unwrap()));
        }

        @Override public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            var count = provisionCount.incrementAndGet();
            lastSpec.set(spec);
            if (deferProvision) return deferCause.promise();
            if (failProvision.get()) {
                return provisionFailure.promise();
            }
            return Promise.success(InstanceInfo.instanceInfo(InstanceId.instanceId("stub-" + count).unwrap(),
                                                             InstanceStatus.RUNNING,
                                                             List.of("127.0.0.1"),
                                                             InstanceType.ON_DEMAND).unwrap());
        }

        /// The per-node listings a reap asked for, and a one-shot hook that runs while the next of them is in flight: after the checks that
        /// precede the listing, before its answer is read.
        final AtomicInteger reapListings = new AtomicInteger();
        private final AtomicReference<Runnable> onNextReapListing = new AtomicReference<>(() -> {});

        void onNextReapListing(Runnable hook) {
            onNextReapListing.set(hook);
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            reapListings.incrementAndGet();
            onNextReapListing.getAndSet(() -> {}).run();

            return reapInventory.listing(node);
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> reapInventory.terminating(ticket.node(), terminateNode(ticket.node(), source)));
        }

        @Override public Promise<Unit> terminateNode(NodeId nodeId) {
            terminateAttempts.incrementAndGet();
            if (failTerminates.get()) {
                return org.pragmatica.lang.utils.Causes.cause("stub provider refused terminate").promise();
            }
            terminateCount.incrementAndGet();
            terminatedIds.add(nodeId);
            inventory.remove(nodeId);
            return Promise.success(Unit.unit());
        }

        @Override public Promise<Unit> reconcileInventory() {
            inventoryReconciliations.incrementAndGet();
            return Promise.unitPromise();
        }

        @Override public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            var call = listCalls.incrementAndGet();
            lastListFilter.set(Map.copyOf(tagFilter));
            if (call > holdListingsAfter.get()) {
                var pending = Promise.<List<InstanceInfo>> promise();
                heldListings.add(new HeldListing(pending, Map.copyOf(tagFilter)));
                return pending;
            }
            return Promise.success(matching(tagFilter));
        }

        @Override public boolean isCloudManaged() {
            return true;
        }
    }
}
