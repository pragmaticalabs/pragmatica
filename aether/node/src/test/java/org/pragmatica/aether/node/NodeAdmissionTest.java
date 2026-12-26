// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.aether.deployment.cluster.CapacityView;
import org.pragmatica.aether.deployment.cluster.CoreVoterReconciler;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;


/// #4778: a node that reports ready is a candidate for work and for a vote once the leader's ADMITTED is committed.
class NodeAdmissionTest {
    private static final NodeId A = new NodeId("a");
    private static final NodeId B = new NodeId("b");
    private static final NodeId C = new NodeId("c");
    private static final NodeId JOINER = new NodeId("joiner");
    /// The second ready node outside the three voters: five voters are wanted, and the selection stays empty while fewer than five are at hand.
    private static final NodeId SPARE = new NodeId("spare");

    private static final VoterConfiguration THREE = new VoterConfiguration(0, new ClusterConfig(List.of(A, B, C)));

    private final Map<AetherKey, AetherValue> committed = new ConcurrentHashMap<>();
    private final Set<NodeId> reporting = ConcurrentHashMap.newKeySet();
    private final Set<NodeId> members = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean leading = new AtomicBoolean(true);
    private final List<NodeId> asked = new CopyOnWriteArrayList<>();
    private final List<Set<NodeId>> rosters = new CopyOnWriteArrayList<>();

    private final NodeAdmission admission = NodeAdmission.nodeAdmission(() -> Set.copyOf(reporting),
                                                                        () -> Set.copyOf(members),
                                                                        CapacityView.overSnapshot(committed),
                                                                        leading::get,
                                                                        this::commitAdmitted);

    @Test
    void aNotAdmittedNode_isNotReadyForWork() {
        report(A, B, C, JOINER);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        assertThat(admission.ready()).containsExactlyInAnyOrder(A, B, C);
        assertThat(admission.candidates(Set.of(A, JOINER))).containsExactly(A);
    }

    @Test
    void aDeletingNode_isNotReadyForWork() {
        report(A, JOINER);
        reserve(JOINER, AdmissionState.DELETING);
        assertThat(admission.ready()).containsExactly(A);
    }

    /// A node without a reservation, or whose reservation records no admission, is ready as before.
    @ParameterizedTest
    @EnumSource(value = AdmissionState.class, names = {"UNKNOWN", "ADMITTED"})
    void aNodeWithoutAReservationOrWithoutARecordedRefusal_isReady(AdmissionState recorded) {
        report(A, JOINER);
        reserve(JOINER, recorded);
        assertThat(admission.ready()).containsExactlyInAnyOrder(A, JOINER);
    }

    @Test
    void theLeaderAdmitsAReadyNode_andOnlyThenItIsReadyForWork() {
        report(A, JOINER);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        assertThat(admission.ready()).doesNotContain(JOINER);
        admission.admitSeen().await().unwrap();
        assertThat(asked).containsExactly(JOINER);
        assertThat(admission.ready()).containsExactlyInAnyOrder(A, JOINER);
    }

    @Test
    void aNodeThatDoesNotReportReady_isNotAdmitted() {
        report(A);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        admission.admitSeen().await().unwrap();
        assertThat(asked).isEmpty();
    }

    /// A machine that joins after its reservation was given up: the pass does not ask for it, although the reservation still says NOT_ADMITTED.
    @Test
    void aNodeWhoseReservationIsReleased_isNotAskedFor() {
        report(A, JOINER);
        members.add(JOINER);
        reserve(JOINER, CapacityReservationPhase.RELEASED, AdmissionState.NOT_ADMITTED);
        admission.admitSeen().await().unwrap();
        assertThat(asked).isEmpty();
        assertThat(admission.ready()).containsExactly(A);
    }

    @Test
    void aNodeThatDoesNotLead_admitsNobody() {
        leading.set(false);
        report(JOINER);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        admission.admitSeen().await().unwrap();
        assertThat(asked).isEmpty();
        assertThat(admission.ready()).isEmpty();
    }

    @Test
    void aRefusedAdmission_leavesTheNodeOut_andDoesNotFailThePass() {
        report(A, JOINER);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        var refusing = NodeAdmission.nodeAdmission(() -> Set.copyOf(reporting),
                                                   () -> Set.copyOf(members),
                                                   CapacityView.overSnapshot(committed),
                                                   leading::get,
                                                   _ -> Causes.cause("refused").promise());

        refusing.admitSeen().await().unwrap();
        assertThat(refusing.ready()).containsExactly(A);
    }

    @Test
    void theVoterStep_asksForTheNodeOnlyAfterItIsAdmitted() {
        report(A, B, C, JOINER, SPARE);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        voterStep(admission).await().unwrap();
        assertThat(rosters).as("no vote before ADMITTED").isEmpty();
        admission.admitSeen().await().unwrap();
        voterStep(admission).await().unwrap();
        assertThat(rosters).containsExactly(Set.of(A, B, C, JOINER));
    }

    /// The leader changes after ADMITTED and before the voter add: the next leader reads the committed admission and adds the voter without
    /// admitting again.
    @Test
    void aLeaderChangeAfterAdmitted_theNextLeaderAddsTheVoter() {
        report(A, B, C, JOINER, SPARE);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        admission.admitSeen().await().unwrap();
        leading.set(false);
        asked.clear();
        var next = NodeAdmission.nodeAdmission(() -> Set.copyOf(reporting),
                                               () -> Set.copyOf(members),
                                               CapacityView.overSnapshot(committed),
                                               () -> true,
                                               this::commitAdmitted);

        next.admitSeen().await().unwrap();
        voterStep(next).await().unwrap();
        assertThat(asked).isEmpty();
        assertThat(rosters).containsExactly(Set.of(A, B, C, JOINER));
    }

    /// A node whose drain completed reports ready again after a rejoin. Its record is final, so it gets no slices.
    @ParameterizedTest
    @EnumSource(value = AdmissionState.class, names = {"DRAINED", "KEPT"})
    void aRejoinedNodeWhoseDrainCompleted_getsNoSlicePlacement(AdmissionState recorded) {
        reserve(JOINER, recorded);

        assertThat(placementReady()).isEqualTo(Option.some(Set.of(B)));
    }

    /// The same node gets no voter seat, and the leader does not admit it again.
    @ParameterizedTest
    @EnumSource(value = AdmissionState.class, names = {"DRAINED", "KEPT"})
    void aRejoinedNodeWhoseDrainCompleted_getsNoVoterSeat(AdmissionState recorded) {
        report(A, B, C, JOINER, SPARE);
        reserve(JOINER, recorded);

        admission.admitSeen().await().unwrap();
        voterStep(admission).await().unwrap();

        assertThat(asked).isEmpty();
        assertThat(rosters).isEmpty();
    }

    /// Slice placement reads its own view of readiness; the same admission applies to it.
    @Test
    void theReadinessThatSlicePlacementReads_leavesTheNodeOutUntilItIsAdmitted() {
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        assertThat(placementReady()).isEqualTo(Option.some(Set.of(B)));
        reserve(JOINER, AdmissionState.ADMITTED);
        assertThat(placementReady()).isEqualTo(Option.some(Set.of(B, JOINER)));
    }

    /// The node's assembly cannot be built by a unit test, so its source is read: every reader of readiness that picks nodes goes through the admission.
    @Test
    void theAssembly_readsReadinessThroughTheAdmission() {
        var code = AssemblySource.stripped();

        assertThat(code).containsOnlyOnce("stableCdmReadyNodesSupplier=nodeAdmission::ready;");
        assertThat(code).containsOnlyOnce("config.self()).map(nodeAdmission::candidates)");
        assertThat(code).containsOnlyOnce("periodicTasks.defer(()->SharedScheduler.scheduleAtFixedRate(nodeAdmission::admitSeen,");
    }

    private Option<Set<NodeId>> placementReady() {
        return AetherNode.readyView(Map.of(B, NodeReportedState.READY, JOINER, NodeReportedState.READY),
                                    NodeReportedStateHolder.nodeReportedStateHolder(() -> true),
                                    A)
                         .map(admission::candidates);
    }

    /// The previous leader stopped before it admitted anybody. The next one admits every member it sees, ready or not; a member still takes no work
    /// before it reports ready, and a node that is not a member stays as it is.
    @Test
    void aLeaderChangeBeforeAdmitted_theNextLeaderAdmitsEveryMemberItSees() {
        members.addAll(List.of(A, B, JOINER));
        report(A);
        reserve(A, AdmissionState.ADMITTED);
        reserve(B, AdmissionState.NOT_ADMITTED);
        reserve(JOINER, AdmissionState.NOT_ADMITTED);
        reserve(C, AdmissionState.NOT_ADMITTED);
        leading.set(false);
        admission.admitSeen().await().unwrap();
        assertThat(asked).as("the previous leader commits nothing").isEmpty();

        var next = NodeAdmission.nodeAdmission(() -> Set.copyOf(reporting),
                                               () -> Set.copyOf(members),
                                               CapacityView.overSnapshot(committed),
                                               () -> true,
                                               this::commitAdmitted);
        next.admitSeen().await().unwrap();

        assertThat(asked).containsExactlyInAnyOrder(B, JOINER);
        assertThat(next.ready()).containsExactly(A);
    }

    private Promise<Unit> voterStep(NodeAdmission view) {
        return CoreVoterReconciler.coreVoterReconciler(A,
                                                       () -> true,
                                                       () -> true,
                                                       () -> Option.some(THREE),
                                                       () -> Option.some(THREE),
                                                       () -> 5,
                                                       view::ready,
                                                       Map::of,
                                                       Set::of,
                                                       Set::of,
                                                       Set::of,
                                                       () -> 3,
                                                       roster -> {
                                                           rosters.add(Set.copyOf(roster.members()));

                                                           return Promise.unitPromise();
                                                       })
                                  .reconcile();
    }

    private Promise<Unit> commitAdmitted(NodeId node) {
        asked.add(node);
        reserve(node, AdmissionState.ADMITTED);

        return Promise.unitPromise();
    }

    private void report(NodeId... nodes) {
        reporting.addAll(List.of(nodes));
    }

    private void reserve(NodeId node, AdmissionState state) {
        reserve(node, CapacityReservationPhase.OBSERVED, state);
    }

    private void reserve(NodeId node, CapacityReservationPhase phase, AdmissionState state) {
        committed.put(new CapacityReservationKey(node),
                      new CapacityReservationValue("east", "binding", "core", phase).withAdmission(state));
    }
}
