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
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.NodeAddress;

import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1055: the argument [TopologyAssembly#topologyManager] hands to `retireExcludedCores` is the reconciler holder it returns.
/// [CoreRetirementWiringTest] passes the supplier in by hand, so a call site that wired some other supplier (here: one that is
/// always empty, which fails closed and retires nothing, ever) would pass it. This test drives the assembly itself: the periodic
/// retirement task it defers, the real topology manager it builds, the drain registry that manager enqueues into.
class CoreRetirementCallSiteTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId VOTER_B = new NodeId("voter-b");
    private static final NodeId YOUNG = new NodeId("young-excluded-core");
    private static final NodeId MATURE = new NodeId("mature-excluded-core");

    /// A collaborator this test does not script answers every `Option` read with "absent" instead of null.
    private static final Answer<Object> ABSENT_OPTIONS = invocation -> invocation.getMethod().getReturnType() == Option.class
                                                                       ? Option.none()
                                                                       : Mockito.RETURNS_DEFAULTS.answer(invocation);

    @SuppressWarnings("unchecked")
    @Test
    void retirementTask_readsTheReconcilerHolderTheAssemblyReturns_drainsMatureNotYoung() throws Exception {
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

        var store = (KVStore<AetherKey, AetherValue>) mock(KVStore.class);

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
        when(cluster.voterConfiguration()).thenReturn(Option.none());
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
        when(fsm.isTrackedAndNotDead(any())).thenReturn(true);
        when(fsm.memberDescriptor(any())).thenReturn(Option.some(descriptor));

        var replacements = mock(NodeReplacementIndex.class);

        when(replacements.retirementProtected()).thenReturn(Set.of());
        when(replacements.voterSwaps()).thenReturn(Map.of());

        var registry = mock(DrainCommandRegistry.class, ABSENT_OPTIONS);
        var deferred = new ArrayList<Supplier<ScheduledFuture<?>>>();
        var outputs = TopologyAssembly.topologyManager(new TopologyAssembly.TopologyManagerInputs(config,
                                                                                                  store,
                                                                                                  cluster,
                                                                                                  new AtomicReference<>(fsm),
                                                                                                  mock(org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.class, ABSENT_OPTIONS),
                                                                                                  DeploymentMap.deploymentMap(),
                                                                                                  () -> Set.of(SELF, VOTER_B, YOUNG, MATURE),
                                                                                                  replacements,
                                                                                                  mock(ClusterSyncCollector.class),
                                                                                                  () -> true,
                                                                                                  MirrorWriters.over(registry),
                                                                                                  () -> Option.some(clusterConfig),
                                                                                                  _ -> org.pragmatica.lang.Promise.success(List.of()),
                                                                                                  mock(GenerationSnapshotSource.class, ABSENT_OPTIONS),
                                                                                                  new AtomicReference<>(),
                                                                                                  deferred::add));
        var reconciler = mock(LeaderReconciler.class);

        when(reconciler.pastDrainSafetyGrace(YOUNG)).thenReturn(false);
        when(reconciler.pastDrainSafetyGrace(MATURE)).thenReturn(true);
        outputs.leaderReconcilerRef().set(reconciler);
        outputs.clusterTopologyManager().activate();

        var task = deferred.getFirst().get();

        try {
            // The wait polls the mock's invocation log from OUTSIDE the mock: `verify(.., timeout(..))` polls inside the intercepted call,
            // so on a registry whose public method is `synchronized` the test thread holds the mock's monitor and the manager's real
            // call blocks on it (#3858 R2: the registry keeps one visible hold per call; the test is the consumer that adapts).
            await().atMost(Duration.ofSeconds(10))
                   .until(() -> requestedAsManager(registry, MATURE));
            verify(registry).requestDrain(MATURE, DrainCommandRegistry.Requester.MANAGER);
            verify(registry, never()).requestDrain(eq(YOUNG), any(DrainCommandRegistry.Requester.class));
            verify(registry, never()).requestDrain(YOUNG);
        } finally {
            task.cancel(false);
        }
    }

    private static boolean requestedAsManager(DrainCommandRegistry registry, NodeId target) {
        return Mockito.mockingDetails(registry)
                      .getInvocations()
                      .stream()
                      .anyMatch(invocation -> invocation.getMethod()
                                                        .getName()
                                                        .equals("requestDrain") && List.of(invocation.getArguments())
                                                                                       .equals(List.of(target,
                                                                                                       DrainCommandRegistry.Requester.MANAGER)));
    }
}
