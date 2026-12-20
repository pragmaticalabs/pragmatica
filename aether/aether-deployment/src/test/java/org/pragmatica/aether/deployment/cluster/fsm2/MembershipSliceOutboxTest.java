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
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.Transition;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.swim.SwimConfig;

import io.netty.buffer.ByteBuf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a item 3: one membership step becomes ONE `LeaderTransaction` whose record CAS expects the committed value verbatim, and the
/// real `KVStore` applier refuses it (EXPECTED, record unchanged) when the record moved and applies it when it did not.
class MembershipSliceOutboxTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N = NodeId.nodeId("member-1").unwrap();
    private static final NodeId N2 = NodeId.nodeId("member-2").unwrap();
    private static final NodeId N3 = NodeId.nodeId("member-3").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override
        public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override
        public <T> T read(ByteBuf buffer) {
            return null;
        }
    });
    private long slot;

    @Test
    void step_withKRecordUpdates_submitsExactlyOneLeaderTransaction() {
        var m = model(slice(admitted(41L)));
        var effects = List.<Effect> of(Effect.RecordUpdate.recordUpdate(N, record(1L)),
                                       Effect.RemoveNodeLease.removeNodeLease(N),
                                       Effect.RecordUpdate.recordUpdate(N2, record(2L)),
                                       Effect.Heartbeat.heartbeat(1L, Set.of(SELF)),
                                       Effect.RecordUpdate.recordUpdate(N3, record(3L)));
        var drafts = m.membership.drafts(Transition.transition(m.membership.state(), effects),
                                         NOW,
                                         Timing.DEFAULT);

        assertThat(drafts.isPresent()).isTrue();
        drafts.or(List.of())
              .forEach(draft -> Outbox.direct(m, draft));

        var submits = flushed(m);

        assertThat(submits).hasSize(1);
        assertThat(submits.getFirst()
                          .kind()).isEqualTo(ClusterModel.SubmitKind.MEMBERSHIP);
        assertThat(submits.getFirst()
                          .transaction()
                          .mutations()).extracting(KVCommand.Mutation::key)
                                       .containsExactly(NodeRecordKey.nodeRecordKey(N),
                                                        NodeRecordKey.nodeRecordKey(N2),
                                                        QuorumHeartbeatKey.INSTANCE,
                                                        NodeRecordKey.nodeRecordKey(N3));
    }

    @Test
    void joinTimeout_aStepOfThreeEffects_isOneTransactionExpectingTheCommittedValue() {
        var m = model(slice(admitted(41L)));
        var submits = flushed(MembershipSlice.onInput(m, ctx(), Input.JoinTimeout.joinTimeout(N)));

        assertThat(submits).hasSize(1);
        assertThat(submits.getFirst()
                          .transaction()
                          .mutations()).singleElement()
                                       .satisfies(mutation -> assertThat(mutation.expected()).isEqualTo(some(admitted(41L))));
    }

    @Test
    void recordCas_whoseExpectedDiffersFromTheCommittedRecord_isRefusedExpectedAndLeavesItUnchanged() {
        commitLeader();
        commit(selfActive(), none(), SELF);
        commit(admitted(41L), none(), N);

        var transaction = readyTransaction(slice(admitted(41L)));
        var moved = renewed(admitted(41L));

        commit(moved, some(admitted(41L)), N);

        var result = apply(transaction);

        assertThat(result.accepted()).isFalse();
        assertThat(result.refusal()
                         .map(KVCommand.Refusal::kind)).isEqualTo(some(KVCommand.RefusalKind.EXPECTED));
        assertThat(store.get(NodeRecordKey.nodeRecordKey(N))).isEqualTo(some(moved));
    }

    @Test
    void recordCas_whoseExpectedIsTheCommittedRecord_applies() {
        commitLeader();
        commit(selfActive(), none(), SELF);
        commit(admitted(41L), none(), N);

        var transaction = readyTransaction(slice(admitted(41L)));
        var result = apply(transaction);

        assertThat(result.accepted()).as("refusal %s", result.refusal())
                                     .isTrue();
        assertThat(store.get(NodeRecordKey.nodeRecordKey(N))
                        .map(NodeRecordValue.class::cast)
                        .map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE));
        assertThat(store.get(NodeRecordKey.nodeRecordKey(N))
                        .map(NodeRecordValue.class::cast)
                        .map(NodeRecordValue::recordEpoch)).isEqualTo(some(2L));
    }

    @Test
    void anUnprojectableRecord_refusesAdmitStatic() {
        var unprojectable = NodeRecordValue.nodeRecordValue(1L,
                                                            NodePhase.UNKNOWN,
                                                            NodeRecordRole.CORE,
                                                            none(),
                                                            none(),
                                                            none(),
                                                            some(BootToken.bootToken(41L)),
                                                            none(),
                                                            none(),
                                                            none(),
                                                            WALL,
                                                            0,
                                                            none());
        var slice = slice(unprojectable);
        var stepped = slice.step(Input.AdmitStatic.admitStatic(N, 42L, MembershipSlice.GLOBAL_RING), NOW, Timing.DEFAULT);

        assertThat(slice.state()
                        .leaderReady()).isTrue();
        assertThat(stepped.drafts()).isEmpty();
        assertThat(stepped.slice()).isEqualTo(slice);
    }

    /// The `NodeReady` activation of `N` the slice derives, as the outbox submits it.
    private KVCommand.LeaderTransaction<AetherKey, AetherValue> readyTransaction(MembershipSlice slice) {
        var m = model(slice);
        var submits = flushed(MembershipSlice.onInput(m, ctx(), Input.NodeReady.nodeReady(N, 41L, 1L)));

        assertThat(submits).hasSize(1);

        return submits.getFirst()
                      .transaction();
    }

    private static MembershipSlice slice(NodeRecordValue recordOfN) {
        return MembershipSlice.emptySlice()
                              .withCommitted(SELF, selfActive())
                              .withCommitted(N, recordOfN)
                              .withLeader(some(LEADER));
    }

    private static ClusterModel model(MembershipSlice slice) {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = slice;

        return m;
    }

    private static List<ClusterEffect.Submit> flushed(ClusterModel m) {
        var ctx = ctx();

        Outbox.flush(m, ctx, false);

        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Submit.class::isInstance)
                  .map(ClusterEffect.Submit.class::cast)
                  .toList();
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

    private static NodeRecordValue selfActive() {
        return value(NodePhase.ACTIVE, 1L, 7L, WALL);
    }

    private static NodeRecordValue admitted(long boot) {
        return value(NodePhase.ADMITTED, 1L, boot, WALL);
    }

    /// The same record one in-phase update later: what another writer committed after the slice read the record.
    private static NodeRecordValue renewed(NodeRecordValue value) {
        return value(value.phase(), value.recordEpoch() + 1, value.bootToken().unwrap().value(), WALL + 1);
    }

    private static NodeRecordValue value(NodePhase phase, long epoch, long boot, long enteredAt) {
        return NodeRecordValue.nodeRecordValue(epoch,
                                               phase,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(boot)),
                                               none(),
                                               none(),
                                               none(),
                                               enteredAt,
                                               0,
                                               none());
    }

    private static NodeRecord record(long boot) {
        return NodeRecord.admitted(boot, MembershipSlice.GLOBAL_RING, 7L);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader() {
        var raw = (KVStore) store;

        raw.processCommitted(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LEADER))), ++slot);
    }

    private void commit(NodeRecordValue value, Option<NodeRecordValue> expected, NodeId node) {
        AetherKey key = NodeRecordKey.nodeRecordKey(node);
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      expected.map(AetherValue.class::cast),
                                                                      some(value));
        var result = apply(new KVCommand.LeaderTransaction<>(key, "seed-" + slot, LEADER, List.of(), List.of(mutation)));

        assertThat(result.accepted()).as("seeding %s: %s", node, result.refusal())
                                     .isTrue();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private KVCommand.TransactionResult apply(KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction) {
        var raw = (KVStore) store;

        return (KVCommand.TransactionResult) ((List<Object>) raw.processCommitted(raw.createBatch(List.of(transaction)),
                                                                                  ++slot)).getFirst();
    }
}
