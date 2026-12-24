// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.deployment.membership.committed.OwnRecordRead;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Lane L9, leader side: the step's `Effect.Heartbeat` (`LeaderBroadcastHeartbeat`) is the ONE `QuorumHeartbeatKey` CAS
/// of its transaction, carrying the next slot and the committed voters as both voters and ballots (A-3). Unreachable in
/// production until lane L7 produces `HeartbeatTick` (C-L9-1; `MembershipStepUnarmedTripwireTest` pins that).
class MembershipSliceHeartbeatTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N = NodeId.nodeId("core-2").unwrap();
    private static final NodeId JOINER = NodeId.nodeId("member-3").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;

    /// Mutation m2 (`Effect.Heartbeat` back to `Stream.empty()`) leaves the step with no draft.
    @Test
    void heartbeatTick_commitsOneQuorumHeartbeat_withTheNextSlotAndTheCommittedVoters() {
        var stepped = leaderSlice().step(Input.HeartbeatTick.heartbeatTick(), NOW, Timing.DEFAULT);

        assertThat(mutations(stepped)).containsExactly(heartbeatPut(none(), 1L));
        assertThat(stepped.slice().state().committedSlot()).isEqualTo(1L);
    }

    @Test
    void heartbeatTick_afterACommittedHeartbeat_expectsItVerbatim_andAdvancesItsSlot() {
        var committed = heartbeat(57L);
        var stepped = leaderSlice().withCommittedHeartbeat(committed)
                                 .step(Input.HeartbeatTick.heartbeatTick(),
                                       NOW,
                                       Timing.DEFAULT);

        assertThat(mutations(stepped)).containsExactly(heartbeatPut(some(committed), 58L));
    }

    /// C-L9-2 must-fail 1: a NEW leader's in-process `committedSlot` is 0 while the committed heartbeat holds slot k. Its first
    /// heartbeat must be k+1, and a node that last accepted slot k and halted on `QuorumTimeout` silent ticks serves on it.
    /// Mutation m1 (the projection drops the committed value) emits slot 1: not above k, so the node stays halted.
    @Test
    void newLeaderFirstHeartbeat_afterACommittedSlot_advancesIt_andAHaltedNodeServesOnIt() {
        var committed = heartbeat(57L);
        var newLeader = leaderSlice().withCommittedHeartbeat(committed);
        var monitor = QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(activeNode()), OwnRecordRead.unwired());

        monitor.onDelivered(committed);
        silentTicks(monitor);
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        var stepped = newLeader.step(Input.HeartbeatTick.heartbeatTick(), NOW, Timing.DEFAULT);

        assertThat(mutations(stepped)).containsExactly(heartbeatPut(some(committed), 58L));
        assertThat(newLeader.state().committedSlot()).isEqualTo(57L);
        monitor.onDelivered(heartbeat(58L));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isTrue();
    }

    /// The same projection from the other side of the failover: the in-process slot of a leader that never emitted is 0,
    /// and the committed value alone lifts it, whichever order the slice learned the leader and the heartbeat in.
    @Test
    void newLeaderFirstHeartbeat_whateverTheOrderOfLeaderAndCommittedHeartbeat_emitsTheNextSlot() {
        var committed = heartbeat(57L);
        var heartbeatFirst = leaderSlice().withCommittedHeartbeat(committed);
        var leaderLast = baseSlice().withCommittedHeartbeat(committed).withLeader(some(LEADER));

        assertThat(mutations(leaderLast.step(Input.HeartbeatTick.heartbeatTick(),
                                             NOW,
                                             Timing.DEFAULT))).isEqualTo(mutations(heartbeatFirst.step(Input.HeartbeatTick.heartbeatTick(),
                                                                                                       NOW,
                                                                                                       Timing.DEFAULT)))
                  .containsExactly(heartbeatPut(some(committed),
                                                58L));
    }

    /// The slice mirrors the KV: a removed heartbeat leaves the next CAS expecting no value, and the slot never goes back.
    @Test
    void withoutCommittedHeartbeat_nextHeartbeatExpectsNoValue_andTheSlotStaysMonotone() {
        var stepped = leaderSlice().withCommittedHeartbeat(heartbeat(57L))
                                 .withoutCommittedHeartbeat()
                                 .step(Input.HeartbeatTick.heartbeatTick(),
                                       NOW,
                                       Timing.DEFAULT);

        assertThat(mutations(stepped)).containsExactly(heartbeatPut(none(), 58L));
    }

    @Test
    void heartbeatTick_withoutALeaderReady_commitsNothing() {
        var notReady = MembershipSlice.emptySlice()
                                      .withCommitted(SELF,
                                                     value(NodePhase.ACTIVE, 7L))
                                      .withCommitted(N,
                                                     value(NodePhase.ACTIVE, 8L));
        var stepped = notReady.step(Input.HeartbeatTick.heartbeatTick(), NOW, Timing.DEFAULT);

        assertThat(notReady.state().leaderReady()).isFalse();
        assertThat(stepped.drafts()).isEmpty();
    }

    /// The voters a heartbeat is issued over are the committed voters only: an ADMITTED joiner casts no ballot.
    private static MembershipSlice leaderSlice() {
        var slice = baseSlice().withLeader(some(LEADER));

        assertThat(slice.state().leaderReady()).isTrue();

        return slice;
    }

    private static MembershipSlice baseSlice() {
        return MembershipSlice.emptySlice()
                              .withCommitted(SELF,
                                             value(NodePhase.ACTIVE, 7L))
                              .withCommitted(N,
                                             value(NodePhase.ACTIVE, 8L))
                              .withCommitted(JOINER,
                                             value(NodePhase.ADMITTED, 9L));
    }

    /// `SELF` ACTIVE in ring 0: the node side of the monitor, no heartbeat observed.
    private static NodeSide activeNode() {
        var record = MembershipSlice.toRecord(value(NodePhase.ACTIVE, 7L)).unwrap();

        return NodeRecordApplier.applyRecord(NodeSide.nodeSide(SELF, record.ring()),
                                             Effect.RecordUpdate.recordUpdate(SELF, record));
    }

    private static void silentTicks(QuorumServingMonitor monitor) {
        var timeout = QuorumTimeout.quorumTimeout(3).unwrap();

        for (var i = 0; i < timeout.ticks(); i++) {
            monitor.onTick(timeout);
        }
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> mutations(MembershipSlice.Stepped stepped) {
        return stepped.drafts()
                      .stream()
                      .flatMap(draft -> draft.mutations()
                                             .stream())
                      .toList();
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> heartbeatPut(Option<QuorumHeartbeatValue> expected,
                                                                           long slot) {
        return new KVCommand.Mutation<>(QuorumHeartbeatKey.INSTANCE,
                                        expected.map(AetherValue.class::cast),
                                        some(heartbeat(slot)));
    }

    private static QuorumHeartbeatValue heartbeat(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, Set.of(SELF, N), Set.of(SELF, N));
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
