// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.Admission;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// A legacy departure never writes the node's membership record, whatever its cause. Legacy re-admits a node after any departure it recorded
/// itself, while a DEPARTED membership record is final: a legacy departure that wrote the record would depart for good a node legacy may still
/// re-admit. So the causes driven here (`NODE_REMOVED`, `WORKER_LEAVE`, `SELF_SHUTDOWN`, the inferred `STALE`) commit their departure row and leave
/// an ACTIVE node record untouched. `UNKNOWN` is the codec sentinel and has no producer. The other direction holds too: a node whose record
/// is DEPARTED is not re-admitted by legacy.
class LegacyDepartureWritesNoNodeRecordTripwireTest {
    private static final String UNTOUCHED = "a legacy departure never writes the membership record";
    private static final NodeId WORKER = NodeId.nodeId("worker-5").unwrap();
    private static final AetherValue.ProcessIncarnation P1 = new AetherValue.ProcessIncarnation(1L, 0x0AL);
    private static final int SETTLING_TICKS = 3;

    /// A core removed by legacy (`NODE_REMOVED`) commits its departure row, and its ACTIVE record is not written.
    @Test
    void nodeRemoved_ofANodeWithAnActiveRecord_writesTheDepartureRowButNoNodeRecord() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, ClusterRig.CORE_2, none(), some(active(9L)));
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.NodeRemoved(ClusterRig.CORE_2));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            assertDepartedWithoutRecord(rig, ClusterRig.CORE_2, DepartureCause.NODE_REMOVED);
        }
    }

    /// A worker that left (`WORKER_LEAVE`) commits its departure row, and its ACTIVE record is not written.
    @Test
    void workerLeave_ofANodeWithAnActiveRecord_writesTheDepartureRowButNoNodeRecord() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, WORKER, none(), some(active(11L)));
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.WorkerLeave(WORKER));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            assertDepartedWithoutRecord(rig, WORKER, DepartureCause.WORKER_LEAVE);
        }
    }

    /// A worker that left in a commanded drain it had acknowledged (`SELF_SHUTDOWN`, #3374) commits its departure row, and its ACTIVE record
    /// is not written. Such a departure has no hold, so C17b removes the row as soon as it is committed: the control reads that removal,
    /// which carries the committed row, and not the store.
    @Test
    void commandedWorkerLeave_ofANodeWithAnActiveRecord_writesTheDepartureRowButNoNodeRecord() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, WORKER, none(), some(active(11L)));
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.WorkerLeave(WORKER, true));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            assertRetiredWithoutRecord(rig, WORKER, DepartureCause.SELF_SHUTDOWN);
        }
    }

    /// A core the backstop infers departed (`STALE`, C17s: it holds a directive and is out of the core view past the removal bound)
    /// commits its departure row, and its ACTIVE record is not written.
    @Test
    void inferredStale_ofANodeWithAnActiveRecord_writesTheDepartureRowButNoNodeRecord() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, ClusterRig.CORE_2, none(), some(active(9L)));
            rig.applier.put(ActivationDirectiveKey.activationDirectiveKey(ClusterRig.CORE_2),
                            ActivationDirectiveValue.core());
            rig.supplied = withCoreView(Set.of(SELF, ClusterRig.CORE_2, ClusterRig.CORE_3));
            rig.activate();
            ticks(rig);
            rig.interpreter.refreshSeams(withCoreView(Set.of(SELF, ClusterRig.CORE_3)));
            rig.settle();
            ticks(rig);
            rig.clock.jump(ClusterRig.bounds().coreRemoval() / 1_000_000L + Timing.DEFAULT.tick());
            rig.settle();
            ticks(rig);
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            assertDepartedWithoutRecord(rig, ClusterRig.CORE_2, DepartureCause.STALE);
        }
    }

    /// A node whose committed record is DEPARTED is not re-admitted by a same-process legacy rejoin; its legacy
    /// departure row is not rewritten ADMITTED and its record stays DEPARTED.
    @Test
    void departedRecord_sameProcessLegacyRejoin_isNotReadmitted() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, ClusterRig.CORE_2, none(), some(departedRecord(9L)));
            rig.departed(ClusterRig.CORE_2, P1);
            rig.activate();
            var recorded = departureOf(rig, ClusterRig.CORE_2);

            rig.interpreter.deliver(new ClusterInput.NodeJoined(ClusterRig.CORE_2, Admission.admission(P1)));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            ticks(rig);
            assertThat(departureOf(rig, ClusterRig.CORE_2).map(NodeDepartureValue::state)).as("no ADMITTED rewrite of the departure row")
                      .isEqualTo(some(DepartureState.DEPARTED));
            assertThat(departureOf(rig, ClusterRig.CORE_2)).as("the row is the one recorded before the rejoin, not a later departure of a landed admission")
                      .isEqualTo(recorded);
            assertThat(phaseOf(rig, ClusterRig.CORE_2)).as("a DEPARTED record never resurrects")
                      .isEqualTo(some(NodePhase.DEPARTED));
        }
    }

    private static void assertDepartedWithoutRecord(ClusterRig rig, NodeId node, DepartureCause cause) {
        await().untilAsserted(() -> assertThat(departureOf(rig, node).flatMap(NodeDepartureValue::cause)).as("control: the legacy departure committed")
                                              .isEqualTo(some(cause)));
        assertRecordUntouched(rig, node);
    }

    private static void assertRetiredWithoutRecord(ClusterRig rig, NodeId node, DepartureCause cause) {
        await().ignoreException(ConcurrentModificationException.class)
             .untilAsserted(() -> assertThat(retiredDepartures(rig, node)).as("control: the legacy departure committed, and C17b removes it")
                                            .contains(some(cause)));
        await().untilAsserted(() -> assertThat(departureOf(rig, node)).as("the departure row is retired")
                                              .isEqualTo(none()));
        assertRecordUntouched(rig, node);
    }

    private static void assertRecordUntouched(ClusterRig rig, NodeId node) {
        // A write of the record that follows the departure would come from a later pass.
        ticks(rig);
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
        assertThat(recordTransactions(rig, node)).as(UNTOUCHED).isEmpty();
        assertThat(phaseOf(rig, node)).as(UNTOUCHED).isEqualTo(some(NodePhase.ACTIVE));
    }

    /// Reconcile ticks, one at a time with a settle after each: `ManualTimerService` runs only the entries present when called.
    private static void ticks(ClusterRig rig) {
        for (var tick = 0; tick < SETTLING_TICKS; tick++) {
            rig.clock.jump(Timing.DEFAULT.tick());
            rig.settle();
        }
    }

    private static Seams withCoreView(Set<NodeId> view) {
        return Seams.UNWIRED.withCountedCores(Set.of(SELF, ClusterRig.CORE_2, ClusterRig.CORE_3))
                            .withReady(Set.of(SELF, ClusterRig.CORE_2, ClusterRig.CORE_3))
                            .withCoreView(some(view));
    }

    private static NodeRecordValue departedRecord(long boot) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.DEPARTED,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(boot)),
                                               none(),
                                               none(),
                                               none(),
                                               ClusterRig.START_WALL,
                                               0,
                                               none());
    }

    private static Option<NodeDepartureValue> departureOf(ClusterRig rig, NodeId node) {
        return rig.store.get(NodeDepartureKey.nodeDepartureKey(node))
                        .map(NodeDepartureValue.class::cast);
    }

    /// The causes of the committed departure rows of `node` that a transaction removes: a removal expects the row as committed.
    private static List<Option<DepartureCause>> retiredDepartures(ClusterRig rig, NodeId node) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .<KVCommand.Mutation<?, ?>> flatMap(transaction -> transaction.mutations()
                                                                                                .stream())
                                  .filter(mutation -> mutation.key()
                                                              .equals(NodeDepartureKey.nodeDepartureKey(node)))
                                  .filter(mutation -> mutation.replacement()
                                                              .isEmpty())
                                  .map(mutation -> mutation.expected()
                                                           .map(NodeDepartureValue.class::cast)
                                                           .flatMap(NodeDepartureValue::cause))
                                  .toList();
    }

    private static Option<NodePhase> phaseOf(ClusterRig rig, NodeId node) {
        return rig.store.get(NodeRecordKey.nodeRecordKey(node))
                        .map(NodeRecordValue.class::cast)
                        .map(NodeRecordValue::phase);
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> recordTransactions(ClusterRig rig, NodeId node) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(transaction -> writes(transaction,
                                                                NodeRecordKey.nodeRecordKey(node)))
                                  .toList();
    }

    private static boolean writes(KVCommand.LeaderTransaction<?, ?> transaction, Object key) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key()
                                                        .equals(key));
    }
}
