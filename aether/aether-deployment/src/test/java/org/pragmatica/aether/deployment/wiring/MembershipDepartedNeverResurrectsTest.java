// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admitted;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.model;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a part 2, item 4 (DepartedNeverResurrects): in one FSM2 run over the real `KVStore` applier, an admitted record departs through
/// the membership step and commits DEPARTED; the late `NodeReady` of the same life that follows is consumed and the record stays DEPARTED,
/// the exact committed value, with no further record transaction. The inputs are delivered directly: nothing produces them in production
/// before L7 (ruling C-L5A-1).
class MembershipDepartedNeverResurrectsTest {
    private static final NodeId JOINER = NodeId.nodeId("member-7").unwrap();
    private static final long JOINER_BOOT = 41L;

    @Test
    void departedCommit_thenAStaleNodeReady_recordStaysDeparted() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(JOINER_BOOT)));
            rig.activate();

            deliver(rig,
                    new ClusterInput.Timer(TimerId.timerId(TimerId.Kind.JOIN_TIMEOUT, JOINER.id()),
                                           model(rig).incarnation()));
            await().untilAsserted(() -> assertThat(phaseOf(rig)).isEqualTo(some(NodePhase.DEPARTED)));

            var departed = recordOf(rig);
            var transactionsAtDeparture = nodeRecordTransactions(rig).size();

            deliver(rig, new ClusterInput.NodeReady(JOINER, JOINER_BOOT, 1L));

            assertThat(recordOf(rig)).as("a DEPARTED record never resurrects")
                                     .isEqualTo(departed);
            assertThat(nodeRecordTransactions(rig)).as("the stale NodeReady writes no record")
                                                   .hasSize(transactionsAtDeparture);
        }
    }

    private static void deliver(ClusterRig rig, ClusterInput input) {
        rig.interpreter.deliver(input);
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
    }

    private static Option<AetherValue> recordOf(ClusterRig rig) {
        return rig.store.get(NodeRecordKey.nodeRecordKey(JOINER));
    }

    private static Option<NodePhase> phaseOf(ClusterRig rig) {
        return recordOf(rig).map(NodeRecordValue.class::cast)
                            .map(NodeRecordValue::phase);
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> nodeRecordTransactions(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(MembershipDepartedNeverResurrectsTest::writesNodeRecord)
                                  .toList();
    }

    private static boolean writesNodeRecord(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key() instanceof NodeRecordKey);
    }
}
