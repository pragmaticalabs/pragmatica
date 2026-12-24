// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.Life;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L6b, ruling C-L6B-1: what the leader's DrainCommand sender emits and refuses, judged on the FSM's own handlers
/// with the committed `DRAINING` record of `N` in the slice. The two guards of [DrainCommands]:
/// - NeverCommandDeadLife: a committed `DRAINING` record whose life `(node, boot)` is in the committed dead set is
///   commanded at no send point (a row put, a leader activation, a tick);
/// - the leader guard: a process whose committed `LeaderValue` does not name it (or names no one) sends nothing at any
///   send point, and resumes sending when the `LeaderValue` names it again.
///
/// Each refusal is read against a control over the same record that DOES send, so a refusal is never an empty list read
/// off a model that could not send at all.
///
/// Activation: a `Rebuild` builds a fresh model whose dead set is empty (nothing routes a `PeerDead` into the FSM until lane
/// L7), so no activation can carry a dead life through the FSM yet. The activation send point is therefore driven by its
/// one call, [DrainCommands#send], over the same model; the put and the tick go through the production [Handlers].
class DrainCommandsTest {
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("core-2").unwrap();
    private static final NodeId N = NodeId.nodeId("member-1").unwrap();
    private static final long BOOT = 11L;
    private static final long EP = 3L;
    private static final long SEQ = 1L;
    private static final long WALL = 1_760_000_000_000L;
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final LeaderValue OTHER_LEADER = LeaderValue.leaderValue(OTHER, 8L);
    private static final ClusterEffect.SendDrainCommand COMMAND = ClusterEffect.SendDrainCommand.sendDrainCommand(N, BOOT, EP, SEQ);

    // -- NeverCommandDeadLife ----------------------------------------------------------------------------------------
    /// Failing input: the dead set is not read, so a dead life is commanded on the put of its committed row.
    @Test
    void deadLife_isNotCommandedOnThePut() {
        var control = putOf(modelOf(leaderSlice()));
        var dead = putOf(modelOf(deadSlice(Life.life(N, BOOT))));

        assertThat(control).as("control: the same record sends when its life is not dead").containsExactly(COMMAND);
        assertThat(dead).isEmpty();
    }

    /// Failing input: the dead set is not read, so a dead life is commanded again on every tick.
    @Test
    void deadLife_isNotCommandedOnATick() {
        var control = tickOf(modelOf(leaderSlice()));
        var dead = tickOf(modelOf(deadSlice(Life.life(N, BOOT))));

        assertThat(control).as("control: the same record sends when its life is not dead").containsExactly(COMMAND);
        assertThat(dead).isEmpty();
    }

    /// Failing input: the dead set is not read, so a successor leader commands a dead life at its activation.
    @Test
    void deadLife_isNotCommandedAtActivation() {
        var control = activationOf(modelOf(leaderSlice()));
        var dead = activationOf(modelOf(deadSlice(Life.life(N, BOOT))));

        assertThat(control).as("control: the same record sends when its life is not dead").containsExactly(COMMAND);
        assertThat(dead).isEmpty();
    }

    /// A life is `(node, boot)`: the dead life of an EARLIER boot of the node does not stop its current drain.
    @Test
    void anEarlierBootsDeadLife_doesNotStopTheCurrentBootsCommand() {
        assertThat(tickOf(modelOf(deadSlice(Life.life(N, BOOT - 1))))).containsExactly(COMMAND);
    }

    // -- the leader guard --------------------------------------------------------------------------------------------
    /// Failing input: the guard is dropped, so a process the committed `LeaderValue` does not name sends on a put and a tick.
    @Test
    void aProcessThatIsNotTheCommittedLeader_sendsNothingOnAPutAndATick() {
        var notLeader = modelOf(leaderSlice());

        notLeader.leader = some(OTHER_LEADER);

        assertThat(putOf(notLeader)).isEmpty();
        assertThat(tickOf(notLeader)).isEmpty();
        assertThat(activationOf(notLeader)).isEmpty();
    }

    /// A process that has seen no `LeaderValue` yet is not the leader either.
    @Test
    void aProcessThatHasSeenNoLeader_sendsNothing() {
        var unknown = modelOf(leaderSlice());

        unknown.leader = none();

        assertThat(putOf(unknown)).isEmpty();
        assertThat(tickOf(unknown)).isEmpty();
    }

    /// A leader after the `LeaderValue` moves to another node: nothing is sent across a put and a tick, and the send resumes
    /// when the `LeaderValue` names it again (the control).
    @Test
    void aLeaderAfterTheLeaderValueMoves_sendsNothing_andResumesWhenItIsNamedAgain() {
        var m = modelOf(leaderSlice());

        assertThat(tickOf(m)).as("control: the leader sends").containsExactly(COMMAND);

        Handlers.handle(m, ctx(), new ClusterInput.LeaderObserved(OTHER_LEADER));

        assertThat(putOf(m)).isEmpty();
        assertThat(tickOf(m)).isEmpty();

        Handlers.handle(m, ctx(), new ClusterInput.LeaderObserved(LEADER));

        assertThat(tickOf(m)).containsExactly(COMMAND);
    }

    // -- drivers -----------------------------------------------------------------------------------------------------
    private static List<ClusterEffect.SendDrainCommand> putOf(ClusterModel m) {
        return sent(ctx -> Handlers.handle(m, ctx, new ClusterInput.KvPut(NodeRecordKey.nodeRecordKey(N), draining())));
    }

    private static List<ClusterEffect.SendDrainCommand> tickOf(ClusterModel m) {
        return sent(ctx -> Handlers.handle(m,
                                           ctx,
                                           new ClusterInput.Timer(TimerId.timerId(TimerId.Kind.TICK), m.incarnation())));
    }

    private static List<ClusterEffect.SendDrainCommand> activationOf(ClusterModel m) {
        return sent(ctx -> DrainCommands.send(m, ctx));
    }

    private static List<ClusterEffect.SendDrainCommand> sent(Consumer<Ctx> step) {
        var ctx = ctx();

        step.accept(ctx);

        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.SendDrainCommand.class::isInstance)
                  .map(ClusterEffect.SendDrainCommand.class::cast)
                  .toList();
    }

    // -- fixtures ----------------------------------------------------------------------------------------------------
    private static ClusterModel modelOf(MembershipSlice slice) {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = slice;

        return m;
    }

    /// The slice with `N`'s committed `DRAINING` record, the committed leader `SELF`, and no dead life.
    private static MembershipSlice leaderSlice() {
        return MembershipSlice.emptySlice()
                              .withCommitted(N, draining())
                              .withLeader(some(LEADER));
    }

    /// The same slice with `dead` in the committed dead set.
    private static MembershipSlice deadSlice(Life dead) {
        var slice = leaderSlice();

        return MembershipSlice.membershipSlice(slice.state()
                                                    .withDeadLife(dead),
                                               slice.committed(),
                                               slice.committedRings(),
                                               slice.committedHeartbeat());
    }

    private static NodeRecordValue draining() {
        return NodeRecordValue.nodeRecordValue(EP,
                                               NodePhase.DRAINING,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(BOOT)),
                                               some(DrainSpec.drainSpec(Global.global(),
                                                                        SEQ,
                                                                        WALL + Timing.DEFAULT.drainTimeout(),
                                                                        DrainCause.COMMANDED)),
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
