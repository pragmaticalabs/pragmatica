// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a part 2, item 3: each node-originated `ClusterInput` arm (`NodeReady`, the `JOIN_TIMEOUT` timer, `AdmitBootOffer`) reaches the
/// membership step through the transition table and becomes its ONE `MEMBERSHIP` transaction. The arms are unarmed in production (ruling
/// C-L5A-1): nothing sends, schedules or constructs them until L7; these tests drive them directly.
class MembershipInputRoutesTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N = NodeId.nodeId("member-1").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;

    @Test
    void nodeReadyArm_ofAnAdmittedNode_commitsItsRecordActiveExpectingTheCommittedValue() {
        var mutation = onlyMutation(handled(slice(some(admitted(41L))), new ClusterInput.NodeReady(N, 41L, 1L)));

        assertThat(mutation.key()).isEqualTo(NodeRecordKey.nodeRecordKey(N));
        assertThat(mutation.expected()).isEqualTo(some(admitted(41L)));
        assertThat(phaseOf(mutation)).isEqualTo(some(NodePhase.ACTIVE));
    }

    @Test
    void joinTimeoutTimerArm_ofAnAdmittedNode_commitsItsRecordDepartedExpectingTheCommittedValue() {
        var timer = new ClusterInput.Timer(TimerId.timerId(TimerId.Kind.JOIN_TIMEOUT, N.id()), 1L);
        var mutation = onlyMutation(handled(slice(some(admitted(41L))), timer));

        assertThat(mutation.key()).isEqualTo(NodeRecordKey.nodeRecordKey(N));
        assertThat(mutation.expected()).isEqualTo(some(admitted(41L)));
        assertThat(phaseOf(mutation)).isEqualTo(some(NodePhase.DEPARTED));
    }

    @Test
    void admitBootOfferArm_ofANodeWithNoRecord_commitsItsRecordAdmittedExpectingNone() {
        var offer = new ClusterInput.AdmitBootOffer(N, 42L, MembershipSlice.GLOBAL_RING);
        var mutation = onlyMutation(handled(slice(none()), offer));

        assertThat(mutation.key()).isEqualTo(NodeRecordKey.nodeRecordKey(N));
        assertThat(mutation.expected()).isEqualTo(none());
        assertThat(phaseOf(mutation)).isEqualTo(some(NodePhase.ADMITTED));
    }

    @Test
    void joinTimeoutTimerArm_ofANodeWithNoRecord_submitsNothing() {
        var timer = new ClusterInput.Timer(TimerId.timerId(TimerId.Kind.JOIN_TIMEOUT, N.id()), 1L);

        assertThat(handled(slice(none()), timer)).isEmpty();
    }

    /// Lane L5b2 (A-6): a drain step's record and `RingStateKey(GLOBAL)` writes leave the outbox as ONE `MEMBERSHIP` transaction,
    /// the ring state's CAS expecting the committed value the slice mirrors. The drain inputs have no `ClusterInput` arm until L7,
    /// so the step is entered through `onInput`. Failing input: the outbox's mirror missing the ring state, so the draft reads as
    /// moved, or the ring state split into its own transaction.
    @Test
    void requestDrain_ofAnActiveNode_submitsRecordAndRingStateAsOneTransaction() {
        var committedRing = RingStateValue.ringStateValue(RingId.Global.global(), none(), 4L, none()).unwrap();
        var m = model(slice(some(value(NodePhase.ACTIVE, 41L))).withCommittedRing(MembershipSlice.GLOBAL_RING_STATE,
                                                                                  committedRing));
        var ctx = ctx();

        MembershipSlice.onInput(m, ctx, Input.RequestDrain.requestDrain(N));
        Outbox.flush(m, ctx, false);
        var submits = membershipSubmits(ctx);

        assertThat(submits).hasSize(1);
        var mutations = submits.getFirst().transaction().mutations();

        assertThat(mutations).extracting(KVCommand.Mutation::key)
                  .containsExactly(NodeRecordKey.nodeRecordKey(N),
                                   MembershipSlice.GLOBAL_RING_STATE);
        assertThat(mutations.getLast().expected()).isEqualTo(some(committedRing));
        assertThat(mutations.getLast().replacement().map(RingStateValue.class::cast).map(RingStateValue::lastDrainSeq)).isEqualTo(some(5L));
    }

    private static List<ClusterEffect.Submit> handled(MembershipSlice slice, ClusterInput input) {
        var m = model(slice);
        var ctx = ctx();

        Handlers.handle(m, ctx, input);
        Outbox.flush(m, ctx, false);

        return membershipSubmits(ctx);
    }

    private static List<ClusterEffect.Submit> membershipSubmits(Ctx ctx) {
        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Submit.class::isInstance)
                  .map(ClusterEffect.Submit.class::cast)
                  .filter(submit -> submit.kind() == ClusterModel.SubmitKind.MEMBERSHIP)
                  .toList();
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> onlyMutation(List<ClusterEffect.Submit> submits) {
        assertThat(submits).hasSize(1);
        assertThat(submits.getFirst()
                          .transaction()
                          .mutations()).hasSize(1);

        return submits.getFirst()
                      .transaction()
                      .mutations()
                      .getFirst();
    }

    private static Option<NodePhase> phaseOf(KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return mutation.replacement()
                       .map(NodeRecordValue.class::cast)
                       .map(NodeRecordValue::phase);
    }

    private static MembershipSlice slice(Option<NodeRecordValue> recordOfN) {
        var withSelf = MembershipSlice.emptySlice()
                                      .withCommitted(SELF, value(NodePhase.ACTIVE, 7L));

        return recordOfN.map(record -> withSelf.withCommitted(N, record))
                        .or(withSelf)
                        .withLeader(some(LEADER));
    }

    private static ClusterModel model(MembershipSlice slice) {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = slice;

        return m;
    }

    private static Ctx ctx() {
        return new Ctx(Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds()), NOW, 1L);
    }

    private static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    TimeSpan.timeSpan(30).seconds(),
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    TimeSpan.timeSpan(5).seconds()
                                            .plus(swim.period())
                                            .plus(MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    private static NodeRecordValue admitted(long boot) {
        return value(NodePhase.ADMITTED, boot);
    }

    private static NodeRecordValue value(NodePhase phase, long boot) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(boot)),
                                               none(),
                                               none(),
                                               none(),
                                               WALL,
                                               0,
                                               none());
    }
}
