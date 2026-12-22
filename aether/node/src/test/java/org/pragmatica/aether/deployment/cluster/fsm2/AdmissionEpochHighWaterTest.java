// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/// #4226 I-EPOCH (design 3.7, rows "epoch high-water" and "concurrent admissions" of 3.6): every admission of any NodeId commits an epoch above
/// every admission epoch committed before it, across retires and NodeIds, through the one cluster-wide high-water written in the admission's own
/// leader transaction and mirrored by the model. Red when the epoch is read from the committed record alone (Joins at the pin: a retired NodeId
/// restarts at 1, and two NodeIds share an epoch), or when the model does not mirror the high-water (the redraft of a refused admission
/// expects a stale value and is refused again).
class AdmissionEpochHighWaterTest {
    private static final long TOKEN_2 = 0x2222L;

    private static MbWorld world() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3);

        w.admit(CORE_1, 0x1111L);
        w.admit(CORE_2, TOKEN_2);
        w.admit(CORE_3, 0x3333L);

        return w;
    }

    private static long epochOf(MbWorld w, NodeId node) {
        return w.recordOf(node)
                .map(NodeDepartureValue::epoch)
                .or(-1L);
    }

    private static Option<NodeId> admittedNode(ClusterEffect.Submit submit) {
        return Option.from(submit.transaction()
                                 .mutations()
                                 .stream()
                                 .map(KVCommand.Mutation::key)
                                 .filter(NodeDepartureKey.class::isInstance)
                                 .map(key -> ((NodeDepartureKey) key).nodeId())
                                 .findFirst());
    }

    private static List<ClusterEffect.Submit> admissionsOf(MbWorld w, NodeId node) {
        return w.h.submits(SubmitKind.ADMISSION)
                  .stream()
                  .filter(submit -> admittedNode(submit).filter(node::equals)
                                                        .isPresent())
                  .toList();
    }

    /// The retirement of `node`'s unit as TerminationRetirement commits it: the record and the directive, in one leader transaction expecting
    /// the values held.
    private static void retireUnit(MbWorld w, NodeId node) {
        var mutations = List.<KVCommand.Mutation<AetherKey, AetherValue>>of(removal(w, new NodeDepartureKey(node)),
                                                                            removal(w, new ActivationDirectiveKey(node)));
        var leader = w.h.committedLeader()
                        .or(new LeaderValue(FsmHarness.SELF, 1L));

        w.h.applyCommand(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutations.getFirst()
                                                                                          .key(),
                                                                                 "retire-" + node.id(),
                                                                                 leader,
                                                                                 List.of(),
                                                                                 mutations));
        w.h.drain();
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> removal(MbWorld w, AetherKey key) {
        return new KVCommand.Mutation<>(key, w.stored(key), Option.none());
    }

    // Red at the pin: the re-admission of a retired NodeId restarts at epoch 1 (Joins:405 `epochOf(expected) + 1` with the record removed),
    // and the second NodeId's first admission is also 1.
    @Test
    void admission_afterARetireAndAnotherNodesAdmission_commitsAnEpochAboveEveryEarlierOne() {
        var w = world();

        w.directive(CORE_2, ActivationDirectiveValue.core())
         .record(CORE_2, DepartureState.DEPARTED, 2L, TOKEN_2, DepartureCause.NODE_REMOVED)
         .activate();
        w.h.deliver(new ClusterInput.NodeJoined(CORE_2, w.admissionOf(CORE_2)));
        assertThat(epochOf(w, CORE_2)).as("control: DEPARTED(2) admitted at 3").isEqualTo(3L);

        w.h.deliver(new ClusterInput.NodeRemoved(CORE_3));
        w.h.deliver(new ClusterInput.NodeJoined(CORE_3, w.admissionOf(CORE_3)));
        var second = epochOf(w, CORE_3);

        assertThat(second).as("the second NodeId's admission is above the first one's").isGreaterThan(3L);

        w.h.deliver(new ClusterInput.NodeRemoved(CORE_2));
        assertThat(w.recordOf(CORE_2).map(NodeDepartureValue::state)).as("control: departed")
                                                                    .isEqualTo(Option.some(DepartureState.DEPARTED));
        retireUnit(w, CORE_2);
        assertThat(w.recordOf(CORE_2)).as("control: the retire removed the record").isEqualTo(Option.none());

        // The id is configured, so the same NodeId boots again (design 3.7): its next departure finds no record (epoch 0), then it rejoins.
        w.h.deliver(new ClusterInput.NodeRemoved(CORE_2));
        w.h.deliver(new ClusterInput.NodeJoined(CORE_2, w.admissionOf(CORE_2)));

        assertThat(w.recordOf(CORE_2).map(NodeDepartureValue::state)).as("control: re-admitted")
                                                                    .isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(epochOf(w, CORE_2)).as("the re-admission is above every epoch committed before it (never a restart at 1)")
                                      .isGreaterThan(second);
    }

    // Red at the pin: two first admissions drafted from one model state commit the same epoch (each expects only its own absent record).
    // Red without the model's high-water arms: the redraft expects the stale (absent) high-water and is refused again.
    @Test
    void twoAdmissions_draftedFromOneRead_bothCommitWithDistinctEpochs_theLoserAfterExactlyOneRefusal() {
        var w = world().activate();

        w.h.deliver(new ClusterInput.NodeRemoved(CORE_2));
        w.h.deliver(new ClusterInput.NodeRemoved(CORE_3));
        w.h.holdKinds = Set.of(SubmitKind.ADMISSION);
        w.h.deliver(new ClusterInput.NodeJoined(CORE_2, w.admissionOf(CORE_2)));
        w.h.deliver(new ClusterInput.NodeJoined(CORE_3, w.admissionOf(CORE_3)));

        var winner = admissionsOf(w, CORE_2);
        var loser = admissionsOf(w, CORE_3);

        assertThat(winner).as("control: one held admission of CORE_2").hasSize(1);
        assertThat(loser).as("control: one held admission of CORE_3").hasSize(1);

        w.h.holdKinds = Set.of();
        w.h.settle(winner.getFirst(), w.h.applyHeld(winner.getFirst().correlationId()));
        w.h.drain();
        w.h.settle(loser.getFirst(), w.h.applyHeld(loser.getFirst().correlationId()));
        w.h.drain();

        assertThat(w.recordOf(CORE_2).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(w.recordOf(CORE_3).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(epochOf(w, CORE_3)).as("distinct epochs").isNotEqualTo(epochOf(w, CORE_2));
        assertThat(admissionsOf(w, CORE_3)).as("the loser: refused once, redrafted once").hasSize(2);
    }
}
