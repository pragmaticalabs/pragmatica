// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.NodeAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1055: the argument [TopologyAssembly#topologyManager] hands to `retireExcludedCores` is the reconciler holder it returns.
/// [CoreRetirementWiringTest] passes the supplier in by hand, so a call site that wired some other supplier (here: one that is
/// always empty, which fails closed and retires nothing, ever) would pass it. This test drives the assembly itself: the periodic
/// retirement task it defers, the real topology manager it builds, and the real drain ledger writer (`LedgerIssuerHarness`) whose committed
/// ledger that manager's ACCEPT lands in (#3413 P11a B7: the ledger outcome, not a registry call, is what the call site produces).
class CoreRetirementCallSiteTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId VOTER_B = new NodeId("voter-b");
    private static final NodeId YOUNG = new NodeId("young-excluded-core");
    private static final NodeId MATURE = new NodeId("mature-excluded-core");
    private static final Artifact SLICE = Artifact.artifact("org.example:floor-slice:1.0.0").unwrap();

    /// A collaborator this test does not script answers every `Option` read with "absent" instead of null.
    private static final Answer<Object> ABSENT_OPTIONS = invocation -> invocation.getMethod().getReturnType() == Option.class
                                                                       ? Option.none()
                                                                       : Mockito.RETURNS_DEFAULTS.answer(invocation);

    @Test
    void retirementTask_readsTheReconcilerHolderTheAssemblyReturns_drainsMatureNotYoung() throws Exception {
        run(new AtomicReference<>(), CoreRetirementCallSiteTest::assertMatureDrainedYoungNot);
    }

    /// The assembly's drain roster reads the slice rows the deployment wiring sets into `sliceRowsRef` (`TopologyAssembly`): with the mature
    /// candidate the ONLY ACTIVE host of a slice, the manager's drain of it breaches the slice floor, so the ledger refuses and holds no entry.
    /// Red when: the roster reads no rows (the floor is then none and the same request commits, as the test above shows).
    @Test
    void retirementTask_withTheMatureCandidateTheOnlyHostOfASlice_isRefusedByTheFloor() throws Exception {
        var rows = new AtomicReference<SliceRowSource>((store, consumer) -> consumer.accept(MATURE, SLICE, SliceState.ACTIVE));

        run(rows, h -> await().during(Duration.ofSeconds(3))
                              .atMost(Duration.ofSeconds(10))
                              .untilAsserted(() -> assertThat(queueTargets(h.ledger())).as("the floor refused the drain of the only host").isEmpty()));
    }

    /// #4284: the gate the assembly hands on (to the community placement actuator) is the one its topology manager bumps on a join.
    /// Red when: the assembly returns another instance, whose tickets no join ever refuses.
    @Test
    void returnedGate_isTheOneTheManagersJoinHandlerBumps() throws Exception {
        runAssembly(new AtomicReference<>(), (_, outputs) -> assertJoinBumpsReturnedGate(outputs));
    }

    private static void assertJoinBumpsReturnedGate(TopologyAssembly.TopologyManagerOutputs outputs) {
        var joined = new NodeId("joined-worker");

        outputs.clusterTopologyManager()
               .onWorkerJoin(WorkerJoinDecision.workerJoinDecision(joined, "worker", HlcClock.hlcClock(SELF).now()));
        assertThat(outputs.gate().decide(joined, Option.none()).incarnation()).isEqualTo(1L);
    }

    private void run(AtomicReference<SliceRowSource> sliceRows, Consumer<LedgerIssuerHarness> check) throws Exception {
        runAssembly(sliceRows, (harness, _) -> check.accept(harness));
    }

    @SuppressWarnings("unchecked")
    private void runAssembly(AtomicReference<SliceRowSource> sliceRows,
                             BiConsumer<LedgerIssuerHarness, TopologyAssembly.TopologyManagerOutputs> check) throws Exception {
        var config = mock(AetherNodeConfig.class);

        when(config.self()).thenReturn(SELF);
        when(config.workerConfig()).thenReturn(Option.none());
        when(config.environment()).thenReturn(Option.none());
        // #2136: the stuck-SYNCING voter episodes read the cluster ping interval when the assembly is built.
        when(config.timeouts()).thenReturn(TimeoutsConfig.timeoutsConfig());
        when(config.autoHeal()).thenReturn(org.pragmatica.aether.environment.AutoHealConfig.DEFAULT);
        when(config.topology()).thenReturn(new TopologyConfig(SELF,
                                                              5,
                                                              timeSpan(1).seconds(),
                                                              timeSpan(10).seconds(),
                                                              List.of(NodeInfo.nodeInfo(SELF, new NodeAddress("127.0.0.1", 9001)),
                                                                      NodeInfo.nodeInfo(VOTER_B,
                                                                                        new NodeAddress("127.0.0.1", 9002)))));

        var clusterConfig = mock(AetherValue.ClusterConfigValue.class);

        when(clusterConfig.coreCount()).thenReturn(2);

        // An unscripted read answers "absent" (the ledger roster reads the committed activation directive through `get`).
        var store = (KVStore<AetherKey, AetherValue>) mock(KVStore.class, ABSENT_OPTIONS);

        Mockito.doReturn(Option.none()).when(store).getTyped(any(), any());
        Mockito.doReturn(Option.some(clusterConfig)).when(store).getTyped(eq(AetherKey.ClusterConfigKey.CURRENT), any());

        var observer = mock(TopologyObserver.class, ABSENT_OPTIONS);
        var leader = mock(LeaderManager.class);
        var cluster = (RabiaNode<KVCommand<AetherKey>>) mock(RabiaNode.class);
        var voters = new VoterConfiguration(1L, new ClusterConfig(List.of(SELF, VOTER_B)));

        when(leader.isLeader()).thenReturn(true);
        when(leader.leader()).thenReturn(Option.some(SELF));
        when(cluster.leaderManager()).thenReturn(leader);
        when(cluster.topologyManager()).thenReturn(observer);
        when(cluster.network()).thenReturn(mock(ClusterNetwork.class));
        // The ledger's disruption budget reads the INSTALLED voters (`DrainRoster`, `installedVoterIds`): with none installed no drain holds a majority.
        when(cluster.voterConfiguration()).thenReturn(Option.some(voters));
        when(cluster.retirementSafeVoters()).thenReturn(Option.some(voters));
        when(cluster.verifiedVoterHistoryIds()).thenReturn(Set.of(SELF, VOTER_B));
        // #3626: a real observer always knows its own node (its construction requires it); the topology manager compares every
        // DRAIN target with it, so the mock answers it as the real one would.
        when(observer.self()).thenReturn(NodeInfo.nodeInfo(SELF, new NodeAddress("127.0.0.1", 9001)));
        when(observer.inQuorum()).thenReturn(() -> true);
        when(observer.reportedActiveNodeCount()).thenReturn(2);

        var descriptor = new MemberDescriptor(Option.none(), "core", "static", "1");
        var fsm = mock(MembershipFsm.class);

        when(fsm.coreCountedMembers()).thenReturn(Set.of(SELF, VOTER_B, YOUNG, MATURE));
        // The slice floor judges a tracked target against the counted members (`DrainRoster#floorFor`).
        when(fsm.broadcastEligibleMembers()).thenReturn(Set.of(SELF, VOTER_B, YOUNG, MATURE));
        when(fsm.countedMembers()).thenReturn(Set.of(SELF, VOTER_B, YOUNG, MATURE));
        when(fsm.isTrackedAndNotDead(any())).thenReturn(true);
        when(fsm.memberDescriptor(any())).thenReturn(Option.some(descriptor));

        var replacements = mock(NodeReplacementIndex.class);

        when(replacements.retirementProtected()).thenReturn(Set.of());
        when(replacements.voterSwaps()).thenReturn(Map.of());

        var lifecycle = mock(org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.class, ABSENT_OPTIONS);

        // The manager's join handler readmits the joined node before anything else reads it.
        when(lifecycle.readmitExternal(any())).thenReturn(org.pragmatica.lang.Promise.unitPromise());

        var h = new LedgerIssuerHarness();

        // Both candidates hold a boot token, so a request for either would commit: the young one is absent from the ledger because the call
        // site never asked, not because the writer had no token to accept it with.
        h.admitted(YOUNG, 11L);
        h.admitted(MATURE, 12L);

        var deferred = new ArrayList<Supplier<ScheduledFuture<?>>>();
        var outputs = TopologyAssembly.topologyManager(new TopologyAssembly.TopologyManagerInputs(config,
                                                                                                  store,
                                                                                                  cluster,
                                                                                                  new AtomicReference<>(fsm),
                                                                                                  lifecycle,
                                                                                                  DeploymentMap.deploymentMap(),
                                                                                                  () -> Set.of(SELF, VOTER_B, YOUNG, MATURE),
                                                                                                  replacements,
                                                                                                  mock(ClusterSyncCollector.class),
                                                                                                  () -> true,
                                                                                                  h.writer(),
                                                                                                  () -> Option.some(clusterConfig),
                                                                                                  _ -> org.pragmatica.lang.Promise.success(List.of()),
                                                                                                  mock(GenerationSnapshotSource.class, ABSENT_OPTIONS),
                                                                                                  sliceRows,
                                                                                                  deferred::add,
                                                                                                  new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        var reconciler = mock(LeaderReconciler.class);

        when(reconciler.pastDrainSafetyGrace(YOUNG)).thenReturn(false);
        when(reconciler.pastDrainSafetyGrace(MATURE)).thenReturn(true);
        outputs.leaderReconcilerRef().set(reconciler);
        outputs.clusterTopologyManager().activate();

        var task = deferred.getFirst().get();

        try {
            check.accept(h, outputs);
        } finally {
            task.cancel(false);
        }
    }

    private static void assertMatureDrainedYoungNot(LedgerIssuerHarness h) {
        await().atMost(Duration.ofSeconds(10))
               .until(() -> queueTargets(h.ledger()).contains(MATURE));
        assertThat(h.ledger().unwrap().queue()).as("the committed ledger holds the mature candidate, as the manager's entry")
                                              .singleElement()
                                              .satisfies(entry -> assertThat(entry.origin()).isEqualTo(Origin.MANAGER));
        assertThat(queueTargets(h.ledger())).as("the young candidate is never asked for").doesNotContain(YOUNG);
        assertThat(h.registry.isDrainRequested(YOUNG)).isFalse();
    }
}
