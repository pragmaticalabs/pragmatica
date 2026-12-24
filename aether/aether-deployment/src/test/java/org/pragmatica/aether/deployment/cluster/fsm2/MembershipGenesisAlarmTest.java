// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimConfig;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.some;

/// C-W1-GENESIS F1b and F1d (#4272; genesis-touchpoint addendum 1, md5 e64a2142, ruling (a)): the leader's two genesis alarms,
/// both on the existing `GENESIS_SEAT_UNREACHABLE` channel and each raised once per entry into its condition.
/// - F1b, refuse-and-alarm: an installed Rabia epoch past 0 with no committed node record. Genesis commits nothing (a later
///   epoch is never a genesis roster) and alarms, with a named log line.
/// - F1d, liveness: gate (d) (a live boot token for every roster member) unmet for longer than `genesis_commit_alarm_after`
///   (provisional: 3 x the tick). One alarm names the roster members with no token.
class MembershipGenesisAlarmTest {
    private static final NodeId SELF = NodeId.nodeId("core-5").unwrap();
    private static final NodeId N2 = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N3 = NodeId.nodeId("core-2").unwrap();
    private static final long TERM = 7L;
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, TERM);
    private static final long SELF_TOKEN = 0x5E1FL;
    private static final long NOW = 1_760_000_005_000L;

    // -- F1b -----------------------------------------------------------------------------------------------------------
    @Test
    void refuse_anEpochPastZeroWithNoRecord_commitsNothing_andAlarmsOncePerEntry() {
        var m = leaderModel(1L, Map.of(N2, 0x22L, N3, 0x33L));
        var first = ctx(NOW);

        assertThat(submits(MembershipSlice.attemptGenesis(m, first))).as("(c) epoch 1 with no record: genesis commits nothing")
                                                                      .isEmpty();
        assertThat(alarms(first)).as("(c) the refusal raises the GENESIS_SEAT_UNREACHABLE alarm")
                                 .extracting(ClusterEffect.Warn::subject)
                                 .containsExactly(MembershipSlice.GENESIS_REFUSED_SUBJECT);
        assertThat(alarms(first).getFirst().message()).as("the alarm names the epoch and the recovery")
                                                     .contains("epoch 1")
                                                     .contains("genesis reset");
        assertThat(logs(first)).as("(c) and a named log line")
                               .anyMatch(line -> line.startsWith(MembershipSlice.GENESIS_REFUSED_LOG));

        var tick = ctx(NOW + tickMs());

        MembershipSlice.attemptGenesis(m, tick);

        assertThat(alarms(tick)).as("once per entry: the next attempt in the same condition raises nothing")
                                .isEmpty();

        m.membership = m.membership.withLeader(some(LeaderValue.leaderValue(N2, TERM + 1)));
        MembershipSlice.attemptGenesis(m, ctx(NOW + 2 * tickMs()));
        m.membership = m.membership.withLeader(some(LeaderValue.leaderValue(SELF, TERM + 2)));
        var reentry = ctx(NOW + 3 * tickMs());

        MembershipSlice.attemptGenesis(m, reentry);

        assertThat(alarms(reentry)).as("leadership lost and regained: a new entry alarms again")
                                   .extracting(ClusterEffect.Warn::subject)
                                   .containsExactly(MembershipSlice.GENESIS_REFUSED_SUBJECT);
    }

    @Test
    void refuse_atEpochZero_raisesNoRefusal() {
        var m = leaderModel(0L, Map.of(N2, 0x22L, N3, 0x33L));
        var ctx = ctx(NOW);

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx))).as("control: every gate true commits genesis")
                                                                    .hasSize(1);
        assertThat(alarms(ctx)).as("an epoch-0 roster is a genesis roster: nothing to refuse")
                               .isEmpty();
    }

    // -- F1d -----------------------------------------------------------------------------------------------------------
    @Test
    void liveness_aRosterMemberWithNoTokenPastTheBound_raisesOneAlarmNamingIt() {
        var m = leaderModel(0L, Map.of(N2, 0x22L));
        var bound = MembershipSlice.genesisCommitAlarmAfterMs(ctx(NOW));
        var start = ctx(NOW);
        var atBound = ctx(NOW + bound);
        var pastBound = ctx(NOW + bound + 1);
        var later = ctx(NOW + 2 * bound);

        assertThat(bound).as("genesis_commit_alarm_after: 3 x the genesis round (the tick)")
                         .isEqualTo(3 * tickMs());

        MembershipSlice.attemptGenesis(m, start);
        MembershipSlice.attemptGenesis(m, atBound);

        assertThat(alarms(start)).as("gate (d) unmet but inside the bound: no alarm")
                                 .isEmpty();
        assertThat(alarms(atBound)).as("at the bound, not past it: no alarm")
                                   .isEmpty();

        MembershipSlice.attemptGenesis(m, pastBound);

        assertThat(alarms(pastBound)).as("past the bound: one alarm on the GENESIS_SEAT_UNREACHABLE channel")
                                     .extracting(ClusterEffect.Warn::subject)
                                     .containsExactly(MembershipSlice.GENESIS_TOKENS_SUBJECT);
        assertThat(alarms(pastBound).getFirst().message()).as("it names the member with no token, the wait and the roster")
                                                         .contains("live boot token of [" + N3.id() + "]")
                                                         .contains((bound + 1) + " ms")
                                                         .contains("roster [" + N2.id() + ", " + N3.id() + ", " + SELF.id() + "]");

        MembershipSlice.attemptGenesis(m, later);

        assertThat(alarms(later)).as("once per entry: no second alarm")
                                 .isEmpty();
        assertThat(submits(m)).as("gate (d) still unmet: nothing committed")
                              .isEmpty();

        m.admissions = m.admissions.put(N3, admission(0x33L));

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx(NOW + 3 * bound)))).as("control: the token arrives, genesis commits")
                                                                                     .hasSize(1);
    }

    /// Re-entry (v4272b F-C): the missing token arrives, so gate (d) clears; the genesis batch it allows is lost (its put
    /// never comes back, nothing commits); then the token is missing again. The second entry waits a fresh bound and alarms
    /// once more.
    @Test
    void liveness_theTokenArrivesWithNoCommitThenGoesMissingAgain_alarmsOncePerEntry() {
        var m = leaderModel(0L, Map.of(N2, 0x22L));
        var bound = MembershipSlice.genesisCommitAlarmAfterMs(ctx(NOW));
        var start = ctx(NOW);
        var firstPast = ctx(NOW + bound + 1);
        var arrived = ctx(NOW + bound + 2);
        var missingAgain = ctx(NOW + bound + 3);
        var insideNewBound = ctx(NOW + 2 * bound + 3);
        var secondPast = ctx(NOW + 2 * bound + 4);

        MembershipSlice.attemptGenesis(m, start);
        MembershipSlice.attemptGenesis(m, firstPast);

        assertThat(alarms(firstPast)).as("first entry, past the bound: one alarm")
                                     .extracting(ClusterEffect.Warn::subject)
                                     .containsExactly(MembershipSlice.GENESIS_TOKENS_SUBJECT);
        assertThat(alarms(firstPast).getFirst().message()).as("it names the member with no token")
                                                         .contains("live boot token of [" + N3.id() + "]");

        m.admissions = m.admissions.put(N3, admission(0x33L));
        MembershipSlice.attemptGenesis(m, arrived);

        assertThat(alarms(arrived)).as("the token arrives: gate (d) clears, no new alarm")
                                   .isEmpty();

        m.admissions = m.admissions.remove(N3);
        MembershipSlice.attemptGenesis(m, missingAgain);
        MembershipSlice.attemptGenesis(m, insideNewBound);

        assertThat(alarms(missingAgain)).as("the token is missing again: a new wait starts, no alarm yet")
                                        .isEmpty();
        assertThat(alarms(insideNewBound)).as("inside the new bound, not past it: no alarm")
                                          .isEmpty();

        MembershipSlice.attemptGenesis(m, secondPast);

        assertThat(alarms(secondPast)).as("second entry, past the new bound: a second alarm")
                                      .extracting(ClusterEffect.Warn::subject)
                                      .containsExactly(MembershipSlice.GENESIS_TOKENS_SUBJECT);
        assertThat(Stream.of(start, firstPast, arrived, missingAgain, insideNewBound, secondPast)
                         .mapToInt(ctx -> alarms(ctx).size())
                         .sum()).as("exactly two alarms overall, one per entry")
                                .isEqualTo(2);
    }

    @Test
    void liveness_aNonLeader_raisesNothing() {
        var m = leaderModel(0L, Map.of(N2, 0x22L));

        m.membership = m.membership.withLeader(some(LeaderValue.leaderValue(N2, TERM)));
        MembershipSlice.attemptGenesis(m, ctx(NOW));
        var pastBound = ctx(NOW + MembershipSlice.genesisCommitAlarmAfterMs(ctx(NOW)) + 1);

        MembershipSlice.attemptGenesis(m, pastBound);

        assertThat(alarms(pastBound)).as("only the LeaderValue holder watches genesis")
                                     .isEmpty();
    }

    // -- fixtures ------------------------------------------------------------------------------------------------------
    /// A model whose node holds the committed LeaderValue, with no committed record, the roster installed at `epoch` and the
    /// peer tokens `tokens`.
    private static ClusterModel leaderModel(long epoch, Map<NodeId, Long> tokens) {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = MembershipSlice.emptySlice()
                                      .withLeader(some(LEADER));
        m.seams = Seams.UNWIRED.withCountedCores(Set.of(SELF, N2, N3))
                               .withCoreRoleMembers(Set.of(SELF, N2, N3))
                               .withRabiaVoters(some(voters(epoch)));
        tokens.forEach((node, token) -> m.admissions = m.admissions.put(node, admission(token)));

        return m;
    }

    private static VoterConfiguration voters(long epoch) {
        return VoterConfiguration.voterConfiguration(epoch, List.of(N2, N3, SELF))
                                 .unwrap();
    }

    private static Admission admission(long token) {
        return Admission.admission(new ProcessIncarnation(1L, token));
    }

    private static long tickMs() {
        return ctx(NOW).settings()
                       .timing()
                       .tick();
    }

    private static List<ClusterEffect.Warn> alarms(Ctx ctx) {
        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Warn.class::isInstance)
                  .map(ClusterEffect.Warn.class::cast)
                  .filter(warn -> warn.code()
                                      .equals(OperatorWarningCode.GENESIS_SEAT_UNREACHABLE.code()))
                  .toList();
    }

    private static List<String> logs(Ctx ctx) {
        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Log.class::isInstance)
                  .map(ClusterEffect.Log.class::cast)
                  .map(ClusterEffect.Log::message)
                  .toList();
    }

    private static List<ClusterEffect.Submit> submits(ClusterModel m) {
        var ctx = ctx(NOW);

        Outbox.flush(m, ctx, false);

        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Submit.class::isInstance)
                  .map(ClusterEffect.Submit.class::cast)
                  .filter(submit -> submit.kind() == ClusterModel.SubmitKind.MEMBERSHIP)
                  .toList();
    }

    private static Ctx ctx(long nowMs) {
        return new Ctx(Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds())
                               .withProcess(new ProcessIncarnation(1L, SELF_TOKEN)),
                       nowMs,
                       1L);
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
