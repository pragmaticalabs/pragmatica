// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.CommunityId;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.LEADER;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a item 2: the membership slice is rebuilt from the committed `NodeRecordKey` rows and kept current by the live puts and
/// removes. Failing input: the Indexer arm removed, or the real `KvSnapshotter` cut dropping `NodeRecordKey` rows, so `Rebuild` leaves the slice empty.
class MembershipSliceRebuildTest {
    private static final NodeId N1 = NodeId.nodeId("member-1").unwrap();
    private static final NodeId N2 = NodeId.nodeId("member-2").unwrap();
    private static final NodeId N3 = NodeId.nodeId("member-3").unwrap();
    private static final NodeId N4 = NodeId.nodeId("member-4").unwrap();

    @Test
    void rebuild_fromASnapshotHoldingNRecords_holdsExactlyThoseN() {
        try (var rig = new ClusterRig()) {
            var committed = Map.of(N1, active(11L), N2, admitted(12L), N3, community(13L));

            committed.forEach((node, value) -> commit(rig, node, none(), some(value)));
            rig.activate();

            var slice = rig.modelAtRebuild.membership();

            assertThat(slice.committed()).isEqualTo(committed);
            assertThat(slice.state()
                            .records()
                            .keySet()).as("the community record is unprojectable and stays out of the projection")
                                      .containsExactlyInAnyOrder(N1, N2);
        }
    }

    @Test
    void livePutsAndRemoves_keepTheSliceCurrent() {
        try (var rig = new ClusterRig()) {
            rig.activate();
            commit(rig, N4, none(), some(admitted(14L)));
            rig.settle();

            assertThat(model(rig).membership()
                                 .committed(N4)).isEqualTo(some(admitted(14L)));

            commit(rig, N4, some(admitted(14L)), none());
            rig.settle();

            assertThat(model(rig).membership()
                                 .committed()).isEmpty();
            assertThat(model(rig).membership()
                                 .state()
                                 .records()).isEmpty();
        }
    }

    static NodeRecordValue admitted(long boot) {
        return value(NodePhase.ADMITTED, boot, none());
    }

    static NodeRecordValue active(long boot) {
        return value(NodePhase.ACTIVE, boot, none());
    }

    static NodeRecordValue community(long boot) {
        return value(NodePhase.ACTIVE, boot, some(CommunityId.communityId("c1")));
    }

    private static NodeRecordValue value(NodePhase phase, long boot, Option<CommunityId> community) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               NodeRecordRole.CORE,
                                               community,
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

    /// One `LeaderTransaction` on `node`'s record, the only write a `LeaderAuthorizedKey` accepts; the applier's result.
    static Object commit(ClusterRig rig, NodeId node, Option<NodeRecordValue> expected, Option<NodeRecordValue> replacement) {
        AetherKey key = new NodeRecordKey(node);
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      expected.map(AetherValue.class::cast),
                                                                      replacement.map(AetherValue.class::cast));

        return rig.applier.commit(List.of(new KVCommand.LeaderTransaction<>(key,
                                                                            "record-" + node.id() + "-" + rig.applier.slot(),
                                                                            LEADER,
                                                                            List.of(),
                                                                            List.of(mutation))))
                          .getFirst();
    }

    static ClusterModel model(ClusterRig rig) {
        return ((ClusterState.Active) rig.interpreter.state()).model();
    }
}
