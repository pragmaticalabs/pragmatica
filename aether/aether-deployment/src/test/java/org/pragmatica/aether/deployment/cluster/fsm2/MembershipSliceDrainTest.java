// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.FenceRecord;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.Life;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.committed.Transition;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId.Community;
import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Lane L5b2 (INV-L1, INV-P, A-6): the record-side drain and the committed per-ring state on the membership slice, unarmed.
/// Every test drives the slice's drafts, and applies a step's ONE transaction back as its put would return (the slice
/// sees a write only once it commits). Each names its failing input.
class MembershipSliceDrainTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId A = NodeId.nodeId("member-a").unwrap();
    private static final NodeId B = NodeId.nodeId("member-b").unwrap();
    private static final NodeId C = NodeId.nodeId("member-c").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;
    private static final long BOOT_A = 21L;
    private static final long BOOT_B = 22L;
    private static final RingFence FENCE_A = RingFence.ringFence(A, BootToken.bootToken(BOOT_A), 1L);

    /// A-6: a RequestDrain writes the record and `RingStateKey(GLOBAL)` in ONE transaction, the ring state carrying the
    /// counter and never a `ringEpoch` (C-L5B-3 am.1), though the in-process GLOBAL epoch moved. Failing input: the GLOBAL
    /// `RingStateKey` write removed, or committed in a transaction of its own (mutant m2).
    @Test
    void requestDrain_ofAnActiveMember_writesRecordAndRingStateInOneTransaction() {
        var stepped = step(leaderSlice(), Input.RequestDrain.requestDrain(A));

        assertThat(stepped.drafts()).as("one transaction: the record and the ring state commit or fail as one")
                  .hasSize(1);
        assertThat(keys(stepped)).containsExactly(NodeRecordKey.nodeRecordKey(A), MembershipSlice.GLOBAL_RING_STATE);
        assertThat(record(stepped, A).flatMap(NodeRecordValue::drain).map(DrainSpec::drainSeq)).isEqualTo(some(1L));
        assertThat(ringWrite(stepped).expected()).isEqualTo(none());
        assertThat(ringValue(stepped)).isEqualTo(some(ringState(1L, none())));
        assertThat(ringValue(stepped).flatMap(RingStateValue::ringEpoch)).as("no epoch reaches the CAS")
                  .isEqualTo(none());
        assertThat(stepped.slice().state().ringEpochOf(MembershipSlice.GLOBAL_RING)).as("the in-process GLOBAL epoch moved, uncommitted")
                  .isGreaterThan(leaderSlice().state().ringEpochOf(MembershipSlice.GLOBAL_RING));
    }

    /// #3980 D1: a drain queued behind the head takes the next drainSeq and is not commanded; only the min-drainSeq head is.
    /// The ring state CAS expects the committed value verbatim. Failing input: the queued node commanded, or a reused seq.
    @Test
    void requestDrain_behindAHead_queuesWithTheNextSeqAndOnlyTheHeadIsCommanded() {
        var headed = committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A)));
        var stepped = step(headed, Input.RequestDrain.requestDrain(B));

        assertThat(record(stepped, B).flatMap(NodeRecordValue::drain).map(DrainSpec::drainSeq)).isEqualTo(some(2L));
        assertThat(ringWrite(stepped).expected()).isEqualTo(some(ringState(1L, none())));
        assertThat(ringValue(stepped)).isEqualTo(some(ringState(2L, none())));
        assertThat(stepped.slice().state().isCommanded(MembershipSlice.GLOBAL_RING, Life.life(A, BOOT_A))).isTrue();
        assertThat(stepped.slice().state().isCommanded(MembershipSlice.GLOBAL_RING, Life.life(B, BOOT_B))).isFalse();
    }

    /// #3980 D2: the head's timeout writes it `DEPARTED` `AT_RISK` (never `SAFE_HALT`), with the drain's own reason, and arms
    /// the ring's fence on that head in the same transaction. Failing input: a `SAFE_HALT` end, or the fence left uncommitted.
    @Test
    void drainHeadTimeout_ofTheHead_writesDepartedAtRiskAndTheFenceInOneTransaction() {
        var headed = committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A)));
        var stepped = step(headed, Input.DrainHeadTimeout.drainHeadTimeout(A));

        assertThat(stepped.drafts()).hasSize(1);
        assertThat(record(stepped, A).map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.DEPARTED));
        assertThat(record(stepped, A).flatMap(NodeRecordValue::drainOutcome)).isEqualTo(some(AtRisk.atRisk("COMMANDED drain, drainSeq 1")));
        assertThat(record(stepped, A).flatMap(NodeRecordValue::drain)).isEqualTo(none());
        assertThat(ringValue(stepped)).isEqualTo(some(ringState(1L, some(FENCE_A))));
    }

    /// Must-fail (1), A-6: a slice rebuilt from the committed `NodeRecordKey`s and `RingStateKey`s alone (a new leader at
    /// activation) has the same head, next drainSeq and fence, and a drain queued after the rebuild gets `lastDrainSeq + 1`,
    /// never a reused seq. Failing input: the projection keeps the previous in-process counter and fence (mutant m1).
    @Test
    void rebuild_fromTheCommittedRows_resumesTheHeadCounterAndFence() {
        var live = fencedWithQueuedB();
        var rebuilt = rebuiltFrom(live);

        for (var slice : List.of(live, rebuilt)) {
            assertThat(slice.state().drainHead(MembershipSlice.GLOBAL_RING)).isEqualTo(some(B));
            assertThat(slice.state().nextDrainSeqOf(MembershipSlice.GLOBAL_RING)).isEqualTo(3L);
            assertThat(slice.state().fenceOf(MembershipSlice.GLOBAL_RING)).isEqualTo(some(FenceRecord.fenceRecord(A,
                                                                                                                  BOOT_A,
                                                                                                                  1L)));
        }

        var queued = step(rebuilt, Input.RequestDrain.requestDrain(C));

        assertThat(record(queued, C).flatMap(NodeRecordValue::drain).map(DrainSpec::drainSeq)).as("never a reused drainSeq")
                  .isEqualTo(some(3L));
        assertThat(ringValue(queued)).isEqualTo(some(ringState(3L, some(FENCE_A))));
    }

    /// Must-fail (2): a DrainReport carrying a lower drainSeq than the committed record's drafts nothing; the same report at
    /// the committed drainSeq is the positive control. Failing input: a stale report ending the drain.
    @Test
    void drainReport_withALowerDrainSeqThanTheCommittedRecord_draftsNothing() {
        var headed = committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A)));
        var epoch = headed.committed(A).unwrap().recordEpoch();

        assertThat(step(headed, Input.DrainReport.drainReport(A, BOOT_A, epoch, 0L, DrainOutcome.SAFE_HALT)).drafts()).isEmpty();
        assertThat(step(headed, Input.DrainReport.drainReport(A, BOOT_A, epoch, 1L, DrainOutcome.SAFE_HALT)).drafts()).hasSize(1);
    }

    /// A-6: the promotion after the lease wait clears the committed fence, and writes it even with no next head. Failing
    /// input: the fence clear left to an effect the post-lease promotion does not emit.
    @Test
    void leaseWindowElapsed_withNoNextHead_writesTheFenceClearAlone() {
        var headed = committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A)));
        var fenced = committedAfter(step(headed, Input.DrainHeadTimeout.drainHeadTimeout(A)));
        var stepped = step(fenced,
                           Input.LeaseWindowElapsed.leaseWindowElapsed(MembershipSlice.GLOBAL_RING, A, BOOT_A, 1L));

        assertThat(keys(stepped)).containsExactly(MembershipSlice.GLOBAL_RING_STATE);
        assertThat(ringWrite(stepped).expected()).isEqualTo(some(ringState(1L, some(FENCE_A))));
        assertThat(ringValue(stepped)).isEqualTo(some(ringState(1L, none())));
    }

    /// The promotion of the queued head and the fence clear commit together.
    @Test
    void leaseWindowElapsed_withAQueuedHead_promotesItAndClearsTheFenceInOneTransaction() {
        var stepped = step(fencedWithQueuedB(),
                           Input.LeaseWindowElapsed.leaseWindowElapsed(MembershipSlice.GLOBAL_RING, A, BOOT_A, 1L));

        assertThat(stepped.drafts()).hasSize(1);
        assertThat(keys(stepped)).containsExactly(NodeRecordKey.nodeRecordKey(B), MembershipSlice.GLOBAL_RING_STATE);
        assertThat(record(stepped, B).flatMap(NodeRecordValue::drain).map(DrainSpec::deadlineMs)).isEqualTo(some(NOW + Timing.DEFAULT.drainTimeout()));
        assertThat(ringValue(stepped)).isEqualTo(some(ringState(2L, none())));
    }

    /// Item 4 (A-6, INV-L1): a ring whose COMMITTED fence is set is held one full push-lease window from activation; a ring
    /// with no committed fence is not held. Failing input: the hold ignores the fence's window (mutant m3).
    @Test
    void activationHolds_ofAFencedRing_isOneFullPushLeaseWindowFromActivation() {
        var activation = NOW + 1_000L;
        var window = Timing.DEFAULT.pushLeaseWindow();

        assertThat(rebuiltFrom(fencedWithQueuedB()).activationHolds(activation, window)).isEqualTo(Map.of(MembershipSlice.GLOBAL_RING,
                                                                                                          activation + window));
        assertThat(committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A))).activationHolds(activation,
                                                                                                           window)).isEmpty();
    }

    /// Item 5a, C-L5B-5: the one builder refuses a core write of `RingStateKey(Community c)`, so it drafts nothing; a ring
    /// with no core key makes the whole step write nothing.
    @Test
    void ringStateWrite_ofACommunityRing_isRefusedAndDraftsNothing() {
        var community = RingStateKey.ringStateKey(Community.community(CommunityId.communityId("c1")));
        var slice = leaderSlice();

        assertThat(MembershipSlice.ringStateWrite(community, none(), 1L, none()).isFailure()).isTrue();
        assertThat(slice.drafts(Transition.transition(slice.state().withDrainSeqIssued(RingId.ringId(2)),
                                                      List.of()),
                                NOW,
                                Timing.DEFAULT)
                        .isEmpty()).as("a changed ring with no core RingStateKey: the step writes nothing")
                  .isTrue();
    }

    /// A ring state already committed is not written again.
    @Test
    void ringStateWrite_ofTheCommittedValue_writesNothing() {
        assertThat(MembershipSlice.ringStateWrite(MembershipSlice.GLOBAL_RING_STATE,
                                                  some(ringState(2L, some(FENCE_A))),
                                                  2L,
                                                  some(FENCE_A)).unwrap()).isEqualTo(none());
        assertThat(MembershipSlice.ringStateWrite(MembershipSlice.GLOBAL_RING_STATE, none(), 0L, none()).unwrap()).isEqualTo(none());
    }

    // -- fixtures --------------------------------------------------------------------------------------------------
    /// A drained head A, B queued behind it, then A's head timeout: A `DEPARTED`, B the head, the ring fenced on A.
    private static MembershipSlice fencedWithQueuedB() {
        var headed = committedAfter(step(leaderSlice(), Input.RequestDrain.requestDrain(A)));
        var queued = committedAfter(step(headed, Input.RequestDrain.requestDrain(B)));

        return committedAfter(step(queued, Input.DrainHeadTimeout.drainHeadTimeout(A)));
    }

    /// A new leader's slice: only the committed rows of `live`, no in-process state.
    private static MembershipSlice rebuiltFrom(MembershipSlice live) {
        var rebuilt = MembershipSlice.emptySlice();

        for (var entry : live.committed().entrySet()) {
            rebuilt = rebuilt.withCommitted(entry.getKey(), entry.getValue());
        }

        for (var entry : live.committedRings().entrySet()) {
            rebuilt = rebuilt.withCommittedRing(entry.getKey(), entry.getValue());
        }

        return rebuilt.withLeader(some(LEADER));
    }

    /// The slice after the step's ONE transaction committed and its puts came back.
    private static MembershipSlice committedAfter(MembershipSlice.Stepped stepped) {
        assertThat(stepped.drafts()).hasSize(1);
        var slice = stepped.slice();

        for (var mutation : stepped.drafts().getFirst().mutations()) {
            slice = applied(slice, mutation);
        }

        return slice;
    }

    private static MembershipSlice applied(MembershipSlice slice, KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return switch (mutation.key()) {
            case NodeRecordKey key -> slice.withCommitted(key.nodeId(),
                                                          (NodeRecordValue) mutation.replacement().unwrap());
            case RingStateKey key -> slice.withCommittedRing(key,
                                                             (RingStateValue) mutation.replacement().unwrap());
            default -> slice;
        };
    }

    private static MembershipSlice.Stepped step(MembershipSlice slice, Input input) {
        return slice.step(input, NOW, Timing.DEFAULT);
    }

    private static List<AetherKey> keys(MembershipSlice.Stepped stepped) {
        return mutations(stepped).stream()
                        .map(KVCommand.Mutation::key)
                        .toList();
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> mutations(MembershipSlice.Stepped stepped) {
        assertThat(stepped.drafts()).hasSize(1);

        return stepped.drafts()
                      .getFirst()
                      .mutations();
    }

    private static Option<NodeRecordValue> record(MembershipSlice.Stepped stepped, NodeId node) {
        return Option.from(mutations(stepped).stream()
                                    .filter(mutation -> mutation.key()
                                                                .equals(NodeRecordKey.nodeRecordKey(node)))
                                    .findFirst())
                     .flatMap(KVCommand.Mutation::replacement)
                     .map(NodeRecordValue.class::cast);
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> ringWrite(MembershipSlice.Stepped stepped) {
        return mutations(stepped).stream()
                        .filter(mutation -> mutation.key() instanceof RingStateKey)
                        .toList()
                        .getFirst();
    }

    private static Option<RingStateValue> ringValue(MembershipSlice.Stepped stepped) {
        return ringWrite(stepped).replacement()
                        .map(RingStateValue.class::cast);
    }

    private static RingStateValue ringState(long lastDrainSeq, Option<RingFence> fence) {
        return RingStateValue.ringStateValue(Global.global(),
                                             none(),
                                             lastDrainSeq,
                                             fence)
                             .unwrap();
    }

    private static MembershipSlice leaderSlice() {
        return MembershipSlice.emptySlice()
                              .withCommitted(SELF,
                                             active(7L))
                              .withCommitted(A,
                                             active(BOOT_A))
                              .withCommitted(B,
                                             active(BOOT_B))
                              .withCommitted(C,
                                             active(23L))
                              .withLeader(some(LEADER));
    }

    private static NodeRecordValue active(long boot) {
        return MembershipSlice.toValue(NodeRecord.admitted(boot, MembershipSlice.GLOBAL_RING, 7L).activated(7L),
                                       none(),
                                       WALL,
                                       Timing.DEFAULT.drainTimeout());
    }
}
