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
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L9, finding F1 (PR 4218): the route end is pinned by `Fsm2RoutesTest` and the slice end by
/// [MembershipSliceHeartbeatTest]; this class drives the committed `QuorumHeartbeatKey` put and remove through the production
/// [Handlers#handle] (the `Indexer.indexHeartbeat` / `Indexer.removeHeartbeat` arms) into the model's slice, and reads the
/// slice only through its observable output: the CAS of the next leader heartbeat (expected value and slot).
class HeartbeatHandlerPathTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N = NodeId.nodeId("core-2").unwrap();
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long NOW = WALL + 5_000L;

    /// Failing input: the put arm returns the model unchanged, so the slice never learns the committed heartbeat and the next
    /// CAS expects no value and restarts at slot 1.
    @Test
    void aCommittedHeartbeatPut_isWhatTheNextHeartbeatExpects_andAdvances() {
        var m = modelOf();
        var committed = heartbeat(57L);

        put(m, committed);

        assertThat(nextHeartbeat(m)).containsExactly(heartbeatPut(some(committed), 58L));
    }

    /// Failing input: the remove arm returns the model unchanged, so the removed heartbeat is still the next CAS's expected
    /// value. The slot does not go back (C-L9-2 projection): the committed slot stays 57 and the next one is 58.
    @Test
    void aCommittedHeartbeatRemove_leavesTheNextHeartbeatExpectingNoValue_andTheSlotStaysMonotone() {
        var m = modelOf();

        put(m, heartbeat(57L));
        assertThat(nextHeartbeat(m)).as("control: after the put the next heartbeat expects it")
                                    .containsExactly(heartbeatPut(some(heartbeat(57L)), 58L));
        remove(m);

        assertThat(nextHeartbeat(m)).containsExactly(heartbeatPut(none(), 58L));
    }

    /// A second committed put replaces the first: the next CAS expects the later value only.
    @Test
    void aSecondCommittedHeartbeatPut_replacesTheFirst() {
        var m = modelOf();
        var second = heartbeat(58L);

        put(m, heartbeat(57L));
        put(m, second);

        assertThat(nextHeartbeat(m)).containsExactly(heartbeatPut(some(second), 59L));
    }

    // -- drivers -----------------------------------------------------------------------------------------------------
    private static void put(ClusterModel m, QuorumHeartbeatValue value) {
        Handlers.handle(m, ctx(), new ClusterInput.KvPut(QuorumHeartbeatKey.INSTANCE, value));
    }

    private static void remove(ClusterModel m) {
        Handlers.handle(m, ctx(), new ClusterInput.KvRemove(QuorumHeartbeatKey.INSTANCE));
    }

    /// The next leader heartbeat the model's slice would commit: its mutations, read off the step.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> nextHeartbeat(ClusterModel m) {
        return m.membership.step(Input.HeartbeatTick.heartbeatTick(), NOW, Timing.DEFAULT)
                .drafts()
                .stream()
                .flatMap(draft -> draft.mutations()
                                       .stream())
                .toList();
    }

    // -- fixtures ----------------------------------------------------------------------------------------------------
    /// A leader-ready slice (`SELF` the committed leader, both voters ACTIVE) and no committed heartbeat.
    private static ClusterModel modelOf() {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = MembershipSlice.emptySlice()
                                      .withCommitted(SELF,
                                                     value(7L))
                                      .withCommitted(N,
                                                     value(8L))
                                      .withLeader(some(LEADER));
        assertThat(m.membership.state().leaderReady()).isTrue();
        assertThat(m.membership.committedHeartbeat().isPresent()).isFalse();

        return m;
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

    private static NodeRecordValue value(long boot) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.ACTIVE,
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

    private static Ctx ctx() {
        return new Ctx(Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds()), WALL, 1L);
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
}
