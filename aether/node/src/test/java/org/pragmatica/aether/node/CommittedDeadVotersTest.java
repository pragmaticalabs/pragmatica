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
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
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

/// O-1219-R, C-RAB-R1 (2), am3 and am5: the two inputs the core voter reconciler's remove-first step reads in production. The committed-dead
/// set is triggered only by the consensus-committed drain ledger's `deadLives` (never by local suspicion), a committed life applies only while
/// membership holds its target Dead at a life of at least the committed one (am5: the local read only vetoes), and the floor is 3.
class CommittedDeadVotersTest {
    private static final NodeId A = new NodeId("a");
    private static final NodeId B = new NodeId("b");
    private static final NodeId C = new NodeId("c");
    private static final NodeId D = new NodeId("d");
    private static final NodeId E = new NodeId("e");

    @Test
    void deadTargets_areTheTargetsOfTheCommittedLedgersDeadLives_thatMembershipHoldsDead() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(DeadLife.deadLife(C, 4), DeadLife.deadLife(D, 1)));
        var fsm = MembershipFsm.membershipFsm();

        died(fsm, C, 4);
        died(fsm, D, 1);

        assertThat(CommittedDeadVoters.deadTargets(Option.some(ledger), Option.some(fsm))).containsExactlyInAnyOrder(C, D);
    }

    @Test
    void deadTargets_withoutACommittedLedger_isEmpty() {
        var fsm = MembershipFsm.membershipFsm();

        died(fsm, C, 1);

        assertThat(CommittedDeadVoters.deadTargets(Option.none(), Option.some(fsm))).as("a Dead verdict alone never triggers").isEmpty();
    }

    /// C-RAB-R1.am5: the membership read vetoes by life. Membership holds c Dead at life 2, the ledger commits c's life 3 (a later life
    /// this observer has not seen end): the committed life does not apply. Control: the committed life 2 applies.
    @Test
    void deadTargets_membershipDeadAtAnEarlierLifeThanTheCommittedOne_vetoesIt() {
        var fsm = MembershipFsm.membershipFsm();

        died(fsm, C, 2);

        assertThat(CommittedDeadVoters.deadTargets(Option.some(deadLives(DeadLife.deadLife(C, 3))), Option.some(fsm)))
            .as("am5: Dead at life 2 does not hold the committed life 3").isEmpty();
        assertThat(CommittedDeadVoters.deadTargets(Option.some(deadLives(DeadLife.deadLife(C, 2))), Option.some(fsm)))
            .as("control: Dead at life 2 holds the committed life 2").containsExactly(C);
    }

    /// C-RAB-R1.am5: no membership state machine yet holds nothing Dead, so a committed life is vetoed and nothing is removed first;
    /// the heal of that voter falls back to the add-first path through `failed`.
    @Test
    void deadTargets_withoutAMembershipStateMachine_isEmpty() {
        assertThat(CommittedDeadVoters.deadTargets(Option.some(deadLives(DeadLife.deadLife(C, 1))), Option.none())).isEmpty();
    }

    /// C-RAB-R1.am5 must-fail (vr1a B1): the ledger committed c's dead life 1, then a SWIM refutation re-admitted the SAME NodeId at life 2
    /// (DEAD to OBSERVED), and c reports READY. The committed life no longer applies: the reconciler at five settled voters, c among them,
    /// does not remove c. Control: while membership held c Dead at life 1, the same reader fed the removal of c.
    @Test
    void refutedVoter_reAdmittedAtALaterLife_andReady_isNotRemoved() {
        var fsm = MembershipFsm.membershipFsm();
        var deadVoters = CommittedDeadVoters.committedDeadVoters(ledgerStore(() -> Option.some(deadLives(DeadLife.deadLife(C, 1)))),
                                                                 () -> Option.some(fsm));
        var requested = new ArrayList<Set<NodeId>>();

        died(fsm, C, 1);
        assertThat(reconciler(List.of(A, B, C, D, E), Set.of(A, B, D, E), Set.of(C), deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("control: the committed life membership holds Dead removes c").containsExactly(Set.of(A, B, D, E));

        requested.clear();
        fsm.onSwimHealthy(C, 2L);

        assertThat(reconciler(List.of(A, B, C, D, E), Set.of(A, B, C, D, E), Set.of(), deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("am5: c re-admitted at life 2 and READY is not removed on its committed life 1").isEmpty();
    }

    /// C-RAB-R1.am5 must-fail (vr1a B1, pins the reconciler's ready filter): c, removed while dead at life 1, is re-admitted at life 2 and
    /// reports READY. The roster {a,b,d,e} is below the desired five, so c is re-seated as on the base: the committed life 1 does not keep
    /// it out of the ready set.
    @Test
    void refutedVoter_reAdmittedAtALaterLife_andReady_isReseated() {
        var fsm = MembershipFsm.membershipFsm();
        var deadVoters = CommittedDeadVoters.committedDeadVoters(ledgerStore(() -> Option.some(deadLives(DeadLife.deadLife(C, 1)))),
                                                                 () -> Option.some(fsm));
        var requested = new ArrayList<Set<NodeId>>();

        died(fsm, C, 1);
        fsm.onSwimHealthy(C, 2L);

        assertThat(reconciler(List.of(A, B, D, E), Set.of(A, B, C, D, E), Set.of(), deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("am5: the re-admitted, READY c is re-seated").containsExactly(Set.of(A, B, C, D, E));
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
        var fsm = MembershipFsm.membershipFsm();
        var deadVoters = CommittedDeadVoters.committedDeadVoters(store, () -> Option.some(fsm));
        var failed = FailedVoterEvidence.failedVoters(Set.of(), Map.of(C, "Dead"));
        var requested = new ArrayList<Set<NodeId>>();

        died(fsm, C, 1);

        assertThat(failed).as("control: the local Dead verdict puts c in the reconciler's failed set").containsExactly(C);
        assertThat(deadVoters.get()).as("no committed dead life: the reader returns nothing").isEmpty();
        assertThat(reconciler(List.of(A, B, C, D, E), Set.of(), failed, deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("a voter dead only by local verdict is not removed").isEmpty();

        ledger.set(Option.some(deadLives(DeadLife.deadLife(C, 1))));

        assertThat(reconciler(List.of(A, B, C, D, E), Set.of(), failed, deadVoters, requested).reconcile().await().isSuccess()).isTrue();
        assertThat(requested).as("control: the committed dead life removes c").containsExactly(Set.of(A, B, D, E));
    }

    @Test
    void voterFloor_isThree_notTheCommittedCoreMin() {
        assertThat(TopologyAssembly.DEFAULT_VOTER_FLOOR).isEqualTo(3);
    }

    /// Membership's production sequence for a voter whose life `life` ends: admitted at that life by a healthy SWIM observation, then DEAD.
    private static void died(MembershipFsm fsm, NodeId node, long life) {
        fsm.onSwimHealthy(node, life);
        fsm.onSwimDeparted(node, life);
    }

    private static DrainLedger deadLives(DeadLife... lives) {
        return DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(lives));
    }

    /// The production reconciler at the installed and settled `roster`, desired five, `ready` the READY candidates, no swap, floor 3.
    private static CoreVoterReconciler reconciler(List<NodeId> roster,
                                                  Set<NodeId> ready,
                                                  Set<NodeId> failed,
                                                  Supplier<Set<NodeId>> deadVoters,
                                                  List<Set<NodeId>> requested) {
        var installed = Option.some(VoterConfiguration.voterConfiguration(0, roster).unwrap());

        return CoreVoterReconciler.coreVoterReconciler(A,
                                                       () -> true,
                                                       () -> true,
                                                       () -> installed,
                                                       () -> installed,
                                                       () -> 5,
                                                       () -> ready,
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
