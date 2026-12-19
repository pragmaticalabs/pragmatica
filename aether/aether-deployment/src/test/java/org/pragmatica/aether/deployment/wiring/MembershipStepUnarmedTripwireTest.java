// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Admission;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admitted;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.GLOBAL_RING_STATE;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commitRing;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.fencedRingState;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.model;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Ruling C-L5A-1: every node-originated membership input (AdmitStatic, NodeReady, JoinTimeout) is handled by the slice but NOT armed in
/// production until lane L7 wires the node sender. Arming it before a sender exists departs live legacy-joined nodes: no `NodeReady` ever
/// arrives, so `join_timeout` departs every admitted record. The production assembly (`ClusterFsm.clusterFsm`, built as `Fsm2System`
/// builds it) must therefore submit no `NodeRecordKey` transaction, whatever the committed records say. Lane L5b2 extends it to the drain
/// (ruling C-L5B-1 am.1): no `RingStateKey` write and no `DRAINING` record, even with a committed fence the activation reads. Production
/// constructors of the nine drain `Input`s: 0 (they are built only in tests until L6b/L7).
class MembershipStepUnarmedTripwireTest {
    private static final NodeId JOINER = NodeId.nodeId("member-7").unwrap();
    private static final AetherValue.ProcessIncarnation JOINER_PROCESS = new AetherValue.ProcessIncarnation(3L, 0x0BL);
    private static final int TICKS_PAST_JOIN_TIMEOUT = 10;

    /// ENABLED tripwire: asserts today's behaviour. When it fails, the step was armed: flip it in L7 with the NodeReady sender.
    @Test
    void productionAssembly_activationRebuildLegacyJoinAndDeparture_submitsNoNodeRecordTransaction() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            commitRing(rig, none(), fencedRingState());
            rig.activate();

            assertThat(model(rig).membership()
                                 .state()
                                 .leaderReady()).as("the slice is ready to act: only the missing arming keeps it inert")
                                                .isTrue();
            assertThat(model(rig).membership()
                                 .committedRing(GLOBAL_RING_STATE)).as("activation read the committed fence")
                                                                   .isEqualTo(some(fencedRingState()));

            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.NodeRemoved(ClusterRig.CORE_2));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            pastAnyJoinTimeout(rig);

            assertThat(nodeRecordTransactions(rig)).as("flip in L7 with the NodeReady sender")
                                                   .isEmpty();
            assertThat(appliedMutations(rig).filter(mutation -> mutation.key() instanceof RingStateKey)
                                            .count()).as("no RingStateKey write, though activation read a committed fence: the drain is unarmed until L7")
                                                     .isZero();
            assertThat(appliedMutations(rig).flatMap(mutation -> mutation.replacement()
                                                                         .stream())
                                       .filter(NodeRecordValue.class::isInstance)
                                       .map(NodeRecordValue.class::cast)
                                       .filter(value -> value.phase() == NodePhase.DRAINING)
                                       .toList()).as("no DRAINING record: the drain is unarmed until L7")
                                                .isEmpty();
        }
    }

    /// The real assertion, for L7: a legacy-joined node's admitted record reaches ACTIVE through its `NodeReady`.
    @Disabled("L7: enable with the NodeReady sender (ruling C-L5A-1); the tripwire above flips in the same change")
    @Test
    void productionAssembly_legacyJoin_recordReachesActiveThroughNodeReady() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();

            await().untilAsserted(() -> assertThat(rig.store.get(NodeRecordKey.nodeRecordKey(JOINER))
                                                            .map(NodeRecordValue.class::cast)
                                                            .map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE)));
        }
    }

    /// Verifier v4137a m1: a `JOIN_TIMEOUT` armed by any timer would leave the assertion green if the clock never moved. The spec gives
    /// `join_timeout` no value (membership.md:262-263), so the span is [#TICKS_PAST_JOIN_TIMEOUT] reconcile ticks (5 min at the 30 s
    /// default): far past any plausible join window. It advances one tick at a time and settles after each, because
    /// `ManualTimerService.advance` runs only the entries present when called, so a timer scheduled in reaction to a tick fires on a later call.
    private static void pastAnyJoinTimeout(ClusterRig rig) {
        for (var tick = 0; tick < TICKS_PAST_JOIN_TIMEOUT; tick++) {
            rig.clock.advance(Timing.DEFAULT.tick());
            rig.settle();
        }
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> nodeRecordTransactions(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(MembershipStepUnarmedTripwireTest::writesNodeRecord)
                                  .toList();
    }

    private static Stream<KVCommand.Mutation<?, ?>> appliedMutations(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .flatMap(transaction -> transaction.mutations()
                                                                     .stream());
    }

    private static boolean writesNodeRecord(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key() instanceof NodeRecordKey);
    }
}
