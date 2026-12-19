// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.CoreVoterReconciler;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// O-1219-R, C-RAB-R1 (2) and am3: the two inputs the core voter reconciler's remove-first step reads in production. The committed-dead
/// set comes only from the consensus-committed drain ledger's `deadLives` (never from local suspicion), and the floor is 3.
class CommittedDeadVotersTest {
    private static final NodeId A = new NodeId("a");
    private static final NodeId B = new NodeId("b");
    private static final NodeId C = new NodeId("c");
    private static final NodeId D = new NodeId("d");
    private static final NodeId E = new NodeId("e");

    @Test
    void deadTargets_areTheTargetsOfTheCommittedLedgersDeadLives() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(DeadLife.deadLife(C, 4), DeadLife.deadLife(D, 1)));

        assertThat(CommittedDeadVoters.deadTargets(Option.some(ledger))).containsExactlyInAnyOrder(C, D);
    }

    @Test
    void deadTargets_withoutACommittedLedger_isEmpty() {
        assertThat(CommittedDeadVoters.deadTargets(Option.none())).isEmpty();
    }

    /// C-RAB-R1.am3 must-fail ("the suspected voter is not removed"): membership holds voter c Dead locally, so it is in the
    /// reconciler's `failed` exactly as `FailedVoterEvidence` computes it, while the committed drain ledger holds no dead life for it.
    /// The reader over the store returns nothing and the reconciler over the reader emits no removal (five voters, no candidate, so a
    /// removal would keep the floor and nothing else stops it). Control: once the ledger commits c's dead life, the same reader
    /// feeds the removal of c.
    @Test
    void locallyDeadVoter_withoutACommittedDeadLife_readsAsNotDead_andNoRemoveIsEmitted() {
        var ledger = new AtomicReference<Option<DrainLedger>>(Option.some(DrainLedger.drainLedger(List.of(), List.of())));
        var store = ledgerStore(ledger::get);
        var deadVoters = CommittedDeadVoters.committedDeadVoters(store);
        var failed = FailedVoterEvidence.failedVoters(Set.of(), Map.of(C, "Dead"));
        var requested = new ArrayList<Set<NodeId>>();

        assertThat(failed).as("control: the local Dead verdict puts c in the reconciler's failed set").containsExactly(C);
        assertThat(deadVoters.get()).as("no committed dead life: the reader returns nothing").isEmpty();
        assertThat(reconciler(failed, deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("a voter dead only by local verdict is not removed").isEmpty();

        ledger.set(Option.some(DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(DeadLife.deadLife(C, 1)))));

        assertThat(reconciler(failed, deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("control: the committed dead life removes c").containsExactly(Set.of(A, B, D, E));
    }

    @Test
    void voterFloor_isThree_notTheCommittedCoreMin() {
        assertThat(TopologyAssembly.DEFAULT_VOTER_FLOOR).isEqualTo(3);
    }

    /// The production reconciler at five installed and settled voters {a..e}, desired five, no candidate, no swap, floor 3.
    private static CoreVoterReconciler reconciler(Set<NodeId> failed, Supplier<Set<NodeId>> deadVoters, List<Set<NodeId>> requested) {
        var installed = Option.some(VoterConfiguration.voterConfiguration(0, List.of(A, B, C, D, E)).unwrap());

        return CoreVoterReconciler.coreVoterReconciler(A,
                                                       () -> true,
                                                       () -> installed,
                                                       () -> installed,
                                                       () -> 5,
                                                       Set::of,
                                                       Map::of,
                                                       Set::of,
                                                       () -> failed,
                                                       deadVoters,
                                                       () -> TopologyAssembly.DEFAULT_VOTER_FLOOR,
                                                       target -> recorded(requested, target));
    }

    @SuppressWarnings("unchecked")
    private static KVStore<AetherKey, AetherValue> ledgerStore(Supplier<Option<DrainLedger>> committed) {
        var store = (KVStore<AetherKey, AetherValue>) mock(KVStore.class);

        when(store.getTyped(DrainLedgerKey.INSTANCE, DrainLedger.class)).thenAnswer(_ -> committed.get());
        return store;
    }

    private static Promise<Unit> recorded(List<Set<NodeId>> requested, ClusterConfig target) {
        requested.add(Set.copyOf(target.members()));
        return Promise.unitPromise();
    }
}
