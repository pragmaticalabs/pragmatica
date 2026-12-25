// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.KvPut;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4509: a core that a leader recorded as DEPARTED becomes the leader itself. No ping of its own reaches it, so no answer can join it, and it
/// must not hold itself DEPARTED until the core-suspicion window is over: a leader is alive by the fact that its FSM is active.
class LeaderOwnRowTest {
    private static final Set<NodeId> ALL_CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final long TOKEN_3 = 0x3333L;
    private static final long RESTARTED_TOKEN_3 = 0x3334L;
    private static final SliceDesiredKey OWN_GOAL = new SliceDesiredKey(CORE_3, ORDERS);

    /// The production order: leader-1 is active and removes core-3; then core-3, running as the process `token`, is elected over the same
    /// committed state and activated.
    private static MbWorld departedCoreBecomesLeader(long token) {
        var earlier = admitted(MbWorld.world(CORE_1, CORE_2, CORE_3), TOKEN_3);

        earlier.target(ORDERS, 3, "CORE_ONLY");
        ALL_CORES.forEach(node -> earlier.directive(node, ActivationDirectiveValue.core())
                                         .instance(node, ORDERS, SliceGoal.ACTIVE, SliceObservedState.ACTIVE, gen(1), earlier.tokens.tokenOf(node)));
        earlier.seams(s -> s.withCoreView(Option.some(ALL_CORES)))
               .activate()
               .refreshSeams(s -> s.withCoreView(Option.some(Set.of(CORE_1, CORE_2))));
        earlier.h.deliver(new ClusterInput.NodeRemoved(CORE_3));
        assertThat(earlier.recordOf(CORE_3).map(NodeDepartureValue::state)).as("precondition").isEqualTo(Option.some(DepartureState.DEPARTED));
        assertThat(earlier.present(OWN_GOAL)).as("precondition: the departure removed the goal").isFalse();

        var next = admitted(new MbWorld(Settings.settings(CORE_3, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds())), token);

        earlier.h.snapshot().entries().forEach(entry -> copy(next, entry));
        next.h.seedQuietly(new SliceObservedKey(CORE_3, ORDERS), row(SliceObservedState.ACTIVE, 2L, gen(1), process(TOKEN_3)));
        next.h.commitLeader(CORE_3, 2L);
        next.seams(s -> s.withCountedCores(ALL_CORES).withReady(ALL_CORES).withCoreView(Option.some(ALL_CORES))).activate();
        assertThat(next.h.isActive()).isTrue();

        return next;
    }

    private static MbWorld admitted(MbWorld w, long token3) {
        w.admit(CORE_1, 0x1111L);
        w.admit(CORE_2, 0x2222L);
        w.admit(CORE_3, token3);

        return w;
    }

    private static void copy(MbWorld to, KvPut entry) {
        to.h.seedQuietly(entry.key(), entry.value());
    }

    // Red when: a leader holds itself DEPARTED after its activation, so its own instance is not placed again until coreSuspicion.
    @Test
    void aCoreRecordedAsDeparted_countsItself_onceItIsTheActiveLeader() {
        var w = departedCoreBecomesLeader(TOKEN_3);

        assertThat(w.counts(CORE_3)).as("the leader counts itself").isTrue();
        assertThat(w.present(OWN_GOAL)).as("its goal is back with no time elapsed").isTrue();
    }

    // Red when: the leader joins itself past a record of its previous process without replacing it, so it still holds itself DEPARTED.
    @Test
    void aRestartedCore_whoseRecordNamesItsPreviousProcess_admitsItself() {
        var w = departedCoreBecomesLeader(RESTARTED_TOKEN_3);

        assertThat(w.recordOf(CORE_3).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.ADMITTED));
        assertThat(w.counts(CORE_3)).as("the leader counts itself").isTrue();
    }
}
