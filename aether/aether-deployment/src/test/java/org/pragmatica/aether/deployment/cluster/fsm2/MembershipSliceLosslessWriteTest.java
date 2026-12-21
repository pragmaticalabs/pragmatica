// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.committed.Transition;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;


/// LOSSLESS WRITE (fix round w1l5a1d, verifier finding M1): a step's record write is emitted only when the value it is encoded
/// as projects back to the step's record on every field the step reads. A lossy write emits no transaction and leaves the slice
/// unchanged; every record L5a writes is lossless and still writes.
class MembershipSliceLosslessWriteTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N = NodeId.nodeId("member-1").unwrap();
    private static final NodeId N2 = NodeId.nodeId("member-2").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;

    @Test
    void admitStatic_onARingOtherThanTheGlobalRing_writesNothingAndLeavesTheSliceUnchanged() {
        var slice = leaderSlice();
        var stepped = slice.step(Input.AdmitStatic.admitStatic(N, 42L, RingId.ringId(2)),
                                 NOW,
                                 Timing.DEFAULT);

        assertThat(slice.state().leaderReady()).isTrue();
        assertThat(stepped.drafts()).isEmpty();
        assertThat(stepped.slice()).isEqualTo(slice);
    }

    /// A core record carries no communityId by spec (membership.md:220), so a prior holding one is unprojectable by design.
    @Test
    void drafts_overAPriorTheWireCannotProject_writeNoTransaction() {
        var effect = Effect.RecordUpdate.recordUpdate(N, NodeRecord.admitted(42L, MembershipSlice.GLOBAL_RING, 7L));
        var plain = value(NodeRecord.admitted(41L, MembershipSlice.GLOBAL_RING, 7L));
        var withCommunity = NodeRecordValue.nodeRecordValue(plain.recordEpoch(),
                                                            plain.phase(),
                                                            plain.role(),
                                                            some(CommunityId.communityId("c1")),
                                                            plain.storageId(),
                                                            plain.placement(),
                                                            plain.bootToken(),
                                                            plain.drain(),
                                                            plain.drainOutcome(),
                                                            plain.replacedBy(),
                                                            plain.phaseEnteredAtMs(),
                                                            plain.reapAttempts(),
                                                            plain.freedAtMs());

        assertThat(drafts(leaderSlice(), List.of(effect)).isEmpty()).isFalse();
        assertThat(drafts(leaderSlice().withCommitted(N, withCommunity), List.of(effect)).isEmpty()).isTrue();
    }

    /// The wire carries a `drainSeq` only in `DRAINING` (the model zeroes it on every exit), so one outside it is lossy.
    @Test
    void drafts_withADrainSeqOutsideDraining_writeNoTransactionEvenForALosslessSibling() {
        var lossless = Effect.RecordUpdate.recordUpdate(N, NodeRecord.admitted(42L, MembershipSlice.GLOBAL_RING, 7L));
        var unheldDrainSeq = Effect.RecordUpdate.recordUpdate(N2,
                                                              NodeRecord.nodeRecord(NodePhase.ADMITTED,
                                                                                    1L,
                                                                                    7L,
                                                                                    43L,
                                                                                    MembershipSlice.GLOBAL_RING,
                                                                                    5L,
                                                                                    DrainOutcome.NONE,
                                                                                    none(),
                                                                                    Set.of()));

        assertThat(drafts(leaderSlice(), List.of(lossless, unheldDrainSeq)).isEmpty()).isTrue();
    }

    @Test
    void admitStatic_onTheGlobalRing_writesTheRecordItProjectsBackTo() {
        var stepped = leaderSlice().step(Input.AdmitStatic.admitStatic(N, 42L, MembershipSlice.GLOBAL_RING),
                                         NOW,
                                         Timing.DEFAULT);

        assertThat(written(stepped)).extracting(NodeRecord::phase, NodeRecord::boot, NodeRecord::ring)
                  .containsExactly(tuple(NodePhase.ADMITTED, 42L, MembershipSlice.GLOBAL_RING));
    }

    @Test
    void unplannedDepart_ofAnActiveRecord_writesItsDepartedRecord() {
        var slice = leaderSlice().withCommitted(N,
                                                value(NodeRecord.admitted(41L, MembershipSlice.GLOBAL_RING, 7L).activated(7L)));
        var stepped = slice.step(Input.UnplannedDepart.unplannedDepart(N), NOW, Timing.DEFAULT);

        assertThat(written(stepped)).extracting(NodeRecord::phase, NodeRecord::ep, NodeRecord::drainOutcome)
                  .containsExactly(tuple(NodePhase.DEPARTED, 3L, DrainOutcome.NONE_UNPLANNED_FAILURE));
    }

    /// The records the step's ONE transaction writes, as they project back from the wire.
    private static List<NodeRecord> written(MembershipSlice.Stepped stepped) {
        assertThat(stepped.drafts()).hasSize(1);

        return stepped.drafts()
                      .getFirst()
                      .mutations()
                      .stream()
                      .map(KVCommand.Mutation::replacement)
                      .flatMap(Option::stream)
                      .filter(NodeRecordValue.class::isInstance)
                      .map(NodeRecordValue.class::cast)
                      .map(MembershipSlice::toRecord)
                      .flatMap(Result::stream)
                      .toList();
    }

    private static Option<List<ClusterModel.TxDraft>> drafts(MembershipSlice slice, List<Effect> effects) {
        return slice.drafts(Transition.transition(slice.state(), effects),
                            NOW,
                            Timing.DEFAULT);
    }

    private static MembershipSlice leaderSlice() {
        return MembershipSlice.emptySlice()
                              .withCommitted(SELF,
                                             value(NodeRecord.admitted(7L, MembershipSlice.GLOBAL_RING, 7L).activated(7L)))
                              .withLeader(some(LEADER));
    }

    private static NodeRecordValue value(NodeRecord record) {
        return MembershipSlice.toValue(record, none(), WALL, Timing.DEFAULT.drainTimeout());
    }
}
