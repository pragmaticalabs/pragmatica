// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.SurplusDrainBlock;
import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// #1055: the voter-excluded core retirement is gated by the drain-safety grace at the ONE line that builds the gate from the
/// reconciler holder inside [TopologyAssembly#retireExcludedCores]. These tests drive that method itself (leader, voter electorate,
/// excluded-core derivation, deployments guard, drain request), so an always-true grace in place of that line drains a core
/// younger than the grace and goes red. [CoreRetirementGraceTest] pins the pieces; this pins that the production path uses them.
class CoreRetirementWiringTest {
    private static final NodeId VOTER_A = new NodeId("voter-a");
    private static final NodeId VOTER_B = new NodeId("voter-b");
    private static final NodeId YOUNG = new NodeId("young-excluded-core");
    private static final NodeId MATURE = new NodeId("mature-excluded-core");
    private static final NodeId HOSTING = new NodeId("mature-core-still-hosting-a-slice");
    private static final Artifact SLICE = Artifact.artifact("org.example:slice:1.0.0").unwrap();

    private static Promise<Unit> retire(ClusterTopologyManager topology, Supplier<LeaderReconciler> reconciler) {
        return retire(topology, reconciler, true, DeploymentMap.deploymentMap());
    }

    @SuppressWarnings("unchecked")
    private static Promise<Unit> retire(ClusterTopologyManager topology,
                                        Supplier<LeaderReconciler> reconciler,
                                        boolean leaderNode,
                                        DeploymentMap deployments) {
        return retire(topology, reconciler, leaderNode, deployments, SurplusRefusals.surplusRefusals((_, _) -> {}));
    }

    @SuppressWarnings("unchecked")
    private static Promise<Unit> retire(ClusterTopologyManager topology,
                                        Supplier<LeaderReconciler> reconciler,
                                        boolean leaderNode,
                                        DeploymentMap deployments,
                                        SurplusRefusals refusals) {
        return retire(topology, reconciler, leaderNode, deployments, refusals, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Promise<Unit> retire(ClusterTopologyManager topology,
                                        Supplier<LeaderReconciler> reconciler,
                                        boolean leaderNode,
                                        DeploymentMap deployments,
                                        SurplusRefusals refusals,
                                        Map<NodeId, HealthHint> suspected) {
        var fsm = mock(MembershipFsm.class);

        when(fsm.coreCountedMembers()).thenReturn(Set.of(VOTER_A, VOTER_B, YOUNG, MATURE, HOSTING));
        when(fsm.coreHealth()).thenAnswer(_ -> coreHealth(suspected));

        return retire(topology, reconciler, leaderNode, deployments, refusals, fsm);
    }

    @SuppressWarnings("unchecked")
    private static Promise<Unit> retire(ClusterTopologyManager topology,
                                        Supplier<LeaderReconciler> reconciler,
                                        boolean leaderNode,
                                        DeploymentMap deployments,
                                        SurplusRefusals refusals,
                                        MembershipFsm fsm) {
        var cluster = (RabiaNode<KVCommand<AetherKey>>) mock(RabiaNode.class);
        var leader = mock(LeaderManager.class);

        when(leader.isLeader()).thenReturn(leaderNode);
        when(cluster.leaderManager()).thenReturn(leader);
        when(cluster.retirementSafeVoters())
            .thenReturn(Option.some(new VoterConfiguration(1L, new ClusterConfig(List.of(VOTER_A, VOTER_B)))));
        when(cluster.verifiedVoterHistoryIds()).thenReturn(Set.of(VOTER_A, VOTER_B));

        var config = mock(AetherValue.ClusterConfigValue.class);

        when(config.coreCount()).thenReturn(2);

        var store = (KVStore<AetherKey, AetherValue>) mock(KVStore.class);

        doReturn(Option.some(config)).when(store).getTyped(any(), any());

        var replacements = mock(NodeReplacementIndex.class);

        when(replacements.retirementProtected()).thenReturn(Set.of());

        return TopologyAssembly.retireExcludedCores(cluster,
                                                    () -> fsm,
                                                    store,
                                                    replacements,
                                                    deployments,
                                                    topology,
                                                    reconciler,
                                                    Set.of(VOTER_A, VOTER_B),
                                                    refusals);
    }

    /// A sample of the membership FSM: VOTER_A is healthy, and each member of `hints` has its hint; nobody is confirmed dead.
    private static Map<NodeId, CoreHealth> coreHealth(Map<NodeId, HealthHint> hints) {
        var sample = new HashMap<NodeId, CoreHealth>();

        sample.put(VOTER_A, CoreHealth.coreHealth(HealthHint.HEALTHY, false));
        hints.forEach((id, hint) -> sample.put(id, CoreHealth.coreHealth(hint, false)));
        return sample;
    }

    private static ClusterTopologyManager topology() {
        var topology = mock(ClusterTopologyManager.class);

        when(topology.scalingHeld(anyString(), any(ClusterTopologyManager.ScalingAsker.class), anyBoolean())).thenReturn(false);
        when(topology.drainNode(any(), any())).thenReturn(Promise.unitPromise());
        return topology;
    }

    private static LeaderReconciler reconcilerWhereYoungIsInsideTheGrace() {
        var reconciler = mock(LeaderReconciler.class);

        when(reconciler.pastDrainSafetyGrace(YOUNG)).thenReturn(false);
        when(reconciler.pastDrainSafetyGrace(MATURE)).thenReturn(true);
        when(reconciler.inFlightSeeded()).thenReturn(true);
        return reconciler;
    }

    @Test
    void retireExcludedCores_youngExcludedCore_isNotDrainedThroughTheProductionPath() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        retire(topology, () -> reconciler).await();

        verify(topology, never()).drainNode(YOUNG, DrainReason.OVERPROVISION_SCALE_DOWN);
    }

    @Test
    void retireExcludedCores_matureExcludedCore_isStillDrainedAsSurplusTrim() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        retire(topology, () -> reconciler).await();

        verify(topology).drainNode(MATURE, DrainReason.OVERPROVISION_SCALE_DOWN);
    }

    /// #1055, open half: the second surplus-trim site obeys the same rule as the reconciler's surplus drain.
    @Test
    void retireExcludedCores_replacementInFlight_drainsNothing() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        when(reconciler.inFlightProvisioningCount()).thenReturn(1);
        retire(topology, () -> reconciler).await();

        verify(topology, never()).drainNode(any(), any());
    }

    @Test
    void retireExcludedCores_memberSuspected_drainsNothing() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        retire(topology,
               () -> reconciler,
               true,
               DeploymentMap.deploymentMap(),
               SurplusRefusals.surplusRefusals((_, _) -> {}),
               Map.of(VOTER_B, HealthHint.SUSPECTED)).await();

        verify(topology, never()).drainNode(any(), any());
    }

    /// #1055: the block lifts with its reason: the next evaluated pass drains the same victim, and each pass told the shared episode its
    /// answer, the block first and then none.
    @Test
    void retireExcludedCores_replacementNoLongerInFlight_drainsTheVictim() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        when(reconciler.inFlightProvisioningCount()).thenReturn(1, 0);
        retire(topology, () -> reconciler).await();
        verify(topology, never()).drainNode(any(), any());

        retire(topology, () -> reconciler).await();

        verify(topology).drainNode(MATURE, DrainReason.OVERPROVISION_SCALE_DOWN);
        verifyBlockedThenClear(reconciler, SurplusDrainBlock.surplusDrainBlock(1, Map.of()));
    }

    @Test
    void retireExcludedCores_memberNoLongerSuspected_drainsTheVictim() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        retireWithHints(topology, reconciler, Map.of(VOTER_B, HealthHint.SUSPECTED));
        verify(topology, never()).drainNode(any(), any());

        retireWithHints(topology, reconciler, Map.of());

        verify(topology).drainNode(MATURE, DrainReason.OVERPROVISION_SCALE_DOWN);
        verifyBlockedThenClear(reconciler, SurplusDrainBlock.surplusDrainBlock(0, Map.of(VOTER_B, CoreHealth.coreHealth(HealthHint.SUSPECTED, false))));
    }

    /// #1055: a zero count of a leader that has not inherited the prior leader's replacements yet does not mean "none in flight".
    @Test
    void retireExcludedCores_inFlightNotSeededYet_drainsNothing() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        when(reconciler.inFlightSeeded()).thenReturn(false);
        retire(topology, () -> reconciler).await();

        verify(topology, never()).drainNode(any(), any());
    }

    /// #1055: the gate is asked after the hold, and the hold is asked with the real victims: a blocked victim is still pending there, so
    /// the block does not close the hold's warning.
    @Test
    void retireExcludedCores_blocked_asksTheCoreHoldWithTheVictimPending() {
        var topology = topology();
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();

        when(reconciler.inFlightProvisioningCount()).thenReturn(1);
        retire(topology, () -> reconciler).await();

        verify(topology).scalingHeld(ClusterTopologyManager.coreSubject(), ClusterTopologyManager.ScalingAsker.RETIREMENT, true);
        verify(topology, never()).scalingHeld(anyString(), any(ClusterTopologyManager.ScalingAsker.class), eq(false));
    }

    private static void retireWithHints(ClusterTopologyManager topology, LeaderReconciler reconciler, Map<NodeId, HealthHint> hints) {
        retire(topology,
               () -> reconciler,
               true,
               DeploymentMap.deploymentMap(),
               SurplusRefusals.surplusRefusals((_, _) -> {}),
               hints).await();
    }

    private static void verifyBlockedThenClear(LeaderReconciler reconciler, Option<SurplusDrainBlock> block) {
        var order = inOrder(reconciler);

        order.verify(reconciler).noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker.RETIREMENT, block);
        order.verify(reconciler).noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker.RETIREMENT, Option.none());
    }

    /// #3358: the production path hands the excluded cores it derived to the hold. With auto-heal disabled (the hold answers held) the
    /// hold is asked for the subject `core` because there are victims, and nothing is drained. The retirement asks on every pass it evaluates, with `pending` = "there is a victim" (an empty victim list asks with false and closes its own answer).
    @Test
    void retireExcludedCores_autoHealDisabled_asksTheCoreHoldForItsVictims_andDrainsNothing() {
        var topology = mock(ClusterTopologyManager.class);
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        when(topology.scalingHeld(anyString(), any(ClusterTopologyManager.ScalingAsker.class), anyBoolean())).thenReturn(true);
        when(topology.drainNode(any(), any())).thenReturn(Promise.unitPromise());

        retire(topology, () -> reconciler).await();

        verify(topology).scalingHeld(ClusterTopologyManager.coreSubject(), ClusterTopologyManager.ScalingAsker.RETIREMENT, true);
        verify(topology, never()).drainNode(any(), any());
    }

    /// #3358: every excluded core still hosting a slice leaves no victim, and that is a pass the retirement evaluated: it asks with
    /// nothing pending (its answer goes false) instead of staying silent, and drains nothing.
    @Test
    void retireExcludedCores_everyCoreStillHosting_asksTheCoreHoldWithNothingPending() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();
        var deployments = DeploymentMap.deploymentMap();

        for (var node : List.of(YOUNG, MATURE, HOSTING)) {
            hostASlice(deployments, node);
        }

        retire(topology, () -> reconciler, true, deployments).await();

        verify(topology).scalingHeld(ClusterTopologyManager.coreSubject(), ClusterTopologyManager.ScalingAsker.RETIREMENT, false);
        verify(topology, never()).drainNode(any(), any());
    }

    /// #3358: a non-leader pass is not an evaluated pass: it asks nothing (its CTM is deactivated and holds no answers).
    @Test
    void retireExcludedCores_nonLeaderPass_neverAsksTheCoreHold() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        retire(topology, () -> reconciler, false, DeploymentMap.deploymentMap()).await();

        verify(topology, never()).scalingHeld(anyString(), any(ClusterTopologyManager.ScalingAsker.class), anyBoolean());
    }

    @Test
    void retireExcludedCores_reconcilerNotPublished_drainsNothing() {
        var topology = topology();

        retire(topology, () -> null).await();

        verify(topology, never()).drainNode(any(), any());
    }

    /// #1055: the suspect leaves the count between the read of the members and the gate: the doubt read before the members still blocks.
    @Test
    void retireExcludedCores_suspectDiesAfterTheMembersWereRead_drainsNothing() {
        var topology = topology();
        var fsm = mock(MembershipFsm.class);
        var dead = new AtomicBoolean();

        when(fsm.coreCountedMembers()).thenAnswer(_ -> dead.getAndSet(true)
                                                       ? Set.of(VOTER_A, YOUNG, MATURE, HOSTING)
                                                       : Set.of(VOTER_A, VOTER_B, YOUNG, MATURE, HOSTING));
        when(fsm.coreHealth()).thenAnswer(_ -> coreHealth(dead.get() ? Map.of() : Map.of(VOTER_B, HealthHint.SUSPECTED)));

        retire(topology,
               CoreRetirementWiringTest::reconcilerWhereEveryCoreIsPastTheGrace,
               true,
               DeploymentMap.deploymentMap(),
               SurplusRefusals.surplusRefusals((_, _) -> {}),
               fsm).await();

        assertThat(dead).as("control: the members were read").isTrue();
        verify(topology, never()).drainNode(any(), any());
    }

    /// #1055: the victims of one pass are drained one after another, so the gate is asked again before each later one.
    @Test
    void retireExcludedCores_memberSuspectedWhileTheFirstDrainIsPending_startsNoSecondDrain() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();
        var firstDrain = Promise.<Unit> promise();
        var hints = new ConcurrentHashMap<NodeId, HealthHint>();

        when(topology.drainNode(any(), any())).thenReturn(firstDrain, Promise.unitPromise());
        var pass = retire(topology, () -> reconciler, true, DeploymentMap.deploymentMap(), SurplusRefusals.surplusRefusals((_, _) -> {}), hints);

        verify(topology, times(1)).drainNode(any(), any());
        hints.put(VOTER_B, HealthHint.SUSPECTED);
        firstDrain.succeed(Unit.unit());
        pass.await();

        verify(topology, times(1)).drainNode(any(), any());
    }

    @Test
    void retireExcludedCores_replacementEntersFlightWhileTheFirstDrainIsPending_startsNoSecondDrain() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        when(reconciler.inFlightProvisioningCount()).thenReturn(0, 1);
        retire(topology, () -> reconciler).await();

        verify(topology, times(1)).drainNode(any(), any());
    }

    /// #1055: a member that turns suspect and is removed while the first drain is pending leaves no suspect behind, but the later victims were
    /// chosen while it still counted.
    @Test
    void retireExcludedCores_memberRemovedWhileTheFirstDrainIsPending_startsNoSecondDrain() {
        var topology = topology();
        var firstDrain = Promise.<Unit> promise();
        var counted = everyCoreCounted();

        when(topology.drainNode(any(), any())).thenReturn(firstDrain, Promise.unitPromise());
        var pass = retireCounting(topology, counted);

        verify(topology, times(1)).drainNode(any(), any());
        counted.remove(VOTER_B);
        firstDrain.succeed(Unit.unit());
        pass.await();

        verify(topology, times(1)).drainNode(any(), any());
    }

    /// #1055: a drained victim leaves the count because of its drain, so that alone does not end the pass.
    @Test
    void retireExcludedCores_onlyTheDrainedVictimsLeaveTheCount_drainsEveryVictimOfThePass() {
        var topology = topology();
        var counted = everyCoreCounted();

        when(topology.drainNode(any(), any())).thenAnswer(call -> {
            counted.remove(call.<NodeId> getArgument(0));
            return Promise.unitPromise();
        });
        retireCounting(topology, counted).await();

        assertThat(counted).as("control: every victim left the count").containsExactlyInAnyOrder(VOTER_A, VOTER_B);
        verify(topology, times(3)).drainNode(any(), any());
    }

    private static Set<NodeId> everyCoreCounted() {
        var counted = ConcurrentHashMap.<NodeId> newKeySet();

        counted.addAll(Set.of(VOTER_A, VOTER_B, YOUNG, MATURE, HOSTING));
        return counted;
    }

    /// A pass over a membership FSM that counts `counted` at each read, with nobody in doubt.
    private static Promise<Unit> retireCounting(ClusterTopologyManager topology, Set<NodeId> counted) {
        var fsm = mock(MembershipFsm.class);

        when(fsm.coreCountedMembers()).thenAnswer(_ -> Set.copyOf(counted));
        when(fsm.coreHealth()).thenAnswer(_ -> coreHealth(Map.of()));
        return retire(topology,
                      CoreRetirementWiringTest::reconcilerWhereEveryCoreIsPastTheGrace,
                      true,
                      DeploymentMap.deploymentMap(),
                      SurplusRefusals.surplusRefusals((_, _) -> {}),
                      fsm);
    }

    /// #1055: a pass nothing interrupts drains every victim.
    @Test
    void retireExcludedCores_nothingBlocks_drainsEveryVictimOfThePass() {
        var topology = topology();
        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        retire(topology, () -> reconciler).await();

        verify(topology, times(3)).drainNode(any(), any());
    }

    private static LeaderReconciler reconcilerWhereEveryCoreIsPastTheGrace() {
        var reconciler = mock(LeaderReconciler.class);

        when(reconciler.pastDrainSafetyGrace(any())).thenReturn(true);
        when(reconciler.inFlightSeeded()).thenReturn(true);
        return reconciler;
    }

    private static DeploymentMap deploymentsHostedOn(NodeId node) {
        var map = DeploymentMap.deploymentMap();

        hostASlice(map, node);
        return map;
    }

    private static void hostASlice(DeploymentMap map, NodeId node) {
        map.onNodeArtifactPut(new ValuePut<>(new KVCommand.Put<>(new AetherKey.NodeArtifactKey(node, SLICE),
                                                                 NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE)),
                                             Option.none()));
    }

    @Test
    void retireExcludedCores_matureCoreStillHostingASlice_isNeverRetiredAndItsEmptyPeerIs() {
        var topology = topology();

        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        retire(topology, () -> reconciler, true, deploymentsHostedOn(HOSTING)).await();

        verify(topology).drainNode(MATURE, DrainReason.OVERPROVISION_SCALE_DOWN);
        verify(topology, never()).drainNode(HOSTING, DrainReason.OVERPROVISION_SCALE_DOWN);
    }

    @Test
    void retireExcludedCores_nonLeader_retiresNothingEvenWhenEveryCoreIsMatureAndEmpty() {
        var topology = topology();

        var reconciler = reconcilerWhereEveryCoreIsPastTheGrace();

        retire(topology, () -> reconciler, false, DeploymentMap.deploymentMap()).await();

        verify(topology, never()).drainNode(any(), any());
    }

    /// #3626: a pass that tries nothing forgets every refusal told so far (SurplusRefusals). A node that is not the leader tries
    /// nothing, so a refusal that returns once it leads again is a new transition and is warned again; while it keeps leading, the
    /// same refusal stays silent.
    @Test
    void retireExcludedCores_nonLeaderPass_forgetsTheToldRefusal_soItIsWarnedAgainOnceLeadingAgain() {
        var warned = new CopyOnWriteArrayList<String>();
        var refusals = SurplusRefusals.surplusRefusals((node, cause) -> warned.add(node.id() + ": " + cause.message()));
        var topology = mock(ClusterTopologyManager.class);
        var reconciler = reconcilerWhereYoungIsInsideTheGrace();
        var empty = DeploymentMap.deploymentMap();

        when(topology.scalingHeld(anyString(), any(ClusterTopologyManager.ScalingAsker.class), anyBoolean())).thenReturn(false);
        when(topology.drainNode(any(), any())).thenReturn(Causes.cause("refused")
                                                                .<Unit>promise());

        retire(topology, () -> reconciler, true, empty, refusals).await();
        retire(topology, () -> reconciler, true, empty, refusals).await();
        assertThat(warned).as("two leading passes, one cause: told once").containsExactly("mature-excluded-core: refused");

        retire(topology, () -> reconciler, false, empty, refusals).await();
        retire(topology, () -> reconciler, true, empty, refusals).await();
        assertThat(warned).as("leadership lost for one pass: the refusal is told again").hasSize(2);
    }
}
