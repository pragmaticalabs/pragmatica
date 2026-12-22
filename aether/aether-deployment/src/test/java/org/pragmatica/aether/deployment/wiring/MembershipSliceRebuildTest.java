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
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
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

    /// Lane L5b2 (A-6): the leader reads the committed `RingStateKey(GLOBAL)` at activation. Failing input: the Indexer's
    /// `RingStateKey` arm removed, so the rebuilt slice starts the drain order at 1 with no fence and holds no ring.
    @Test
    void rebuild_fromASnapshotHoldingTheGlobalRingState_resumesItsCounterAndFence() {
        try (var rig = new ClusterRig()) {
            var fenced = fencedRingState();

            commit(rig, N1, none(), some(active(11L)));
            commitRing(rig, none(), fenced);
            rig.activate();
            var slice = rig.modelAtRebuild.membership();

            assertThat(slice.committedRing(GLOBAL_RING_STATE)).isEqualTo(some(fenced));
            assertThat(slice.state().nextDrainSeq().values()).as("lastDrainSeq + 1, never derived from records")
                      .containsExactly(5L);
            assertThat(slice.state().ringFenceHolder().values()).hasSize(1);
            assertThat(slice.activationHolds(1_000L, 30L).values()).as("a fenced ring is held one full push-lease window from activation")
                      .containsExactly(1_030L);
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

    /// An `ADMITTED` record whose phase was entered at wall time `phaseEnteredAtMs` (the committing leader's clock): the join
    /// deadline is measured from it (v4275a F3).
    static NodeRecordValue admittedAt(long boot, long phaseEnteredAtMs) {
        return value(NodePhase.ADMITTED, boot, none(), phaseEnteredAtMs);
    }

    static NodeRecordValue active(long boot) {
        return value(NodePhase.ACTIVE, boot, none());
    }

    static NodeRecordValue community(long boot) {
        return value(NodePhase.ACTIVE, boot, some(CommunityId.communityId("c1")));
    }

    private static NodeRecordValue value(NodePhase phase, long boot, Option<CommunityId> community) {
        return value(phase, boot, community, ClusterRig.START_WALL);
    }

    private static NodeRecordValue value(NodePhase phase, long boot, Option<CommunityId> community, long phaseEnteredAtMs) {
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
                                               phaseEnteredAtMs,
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

    static final RingStateKey GLOBAL_RING_STATE = RingStateKey.ringStateKey(RingId.Global.global());

    /// GLOBAL's committed state after four drains whose fourth head timed out: `lastDrainSeq` 4, fenced on that head.
    static RingStateValue fencedRingState() {
        return RingStateValue.ringStateValue(RingId.Global.global(),
                                             none(),
                                             4L,
                                             some(RingFence.ringFence(N3,
                                                                      BootToken.bootToken(13L),
                                                                      4L)))
                             .unwrap();
    }

    /// One `LeaderTransaction` on GLOBAL's ring state, the only write a `LeaderAuthorizedKey` accepts; the applier's result.
    static Object commitRing(ClusterRig rig, Option<RingStateValue> expected, RingStateValue replacement) {
        AetherKey key = GLOBAL_RING_STATE;
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      expected.map(AetherValue.class::cast),
                                                                      some(replacement));

        return rig.applier.commit(List.of(new KVCommand.LeaderTransaction<>(key,
                                                                            "ring-state-" + rig.applier.slot(),
                                                                            LEADER,
                                                                            List.of(),
                                                                            List.of(mutation))))
                          .getFirst();
    }

    static ClusterModel model(ClusterRig rig) {
        return ((ClusterState.Active) rig.interpreter.state()).model();
    }
}
