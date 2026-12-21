// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeLifecycle;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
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

/// C-W1-GENESIS (#4268), lane L7-0: membership genesis (`LeaderGenesisAttempt` in `GenesisMode = "full"`). The leader commits one
/// `ACTIVE` voter record per member of the installed Rabia epoch-0 roster, in ONE `LeaderTransaction`, under gates (a)-(d); once only is
/// earned by the fence (every CAS expects no row), and fairness re-attempts on every activation and every tick.
class MembershipGenesisTest {
    /// The LeaderValue holder is deliberately NOT the least roster member (deliverable 3: the model's leader is `min(agreeSet)`).
    private static final NodeId SELF = NodeId.nodeId("core-5").unwrap();
    private static final NodeId N2 = NodeId.nodeId("core-1").unwrap();
    private static final NodeId N3 = NodeId.nodeId("core-2").unwrap();
    /// A core the placement audience counts but the Rabia roster does not hold: genesis must not read its roster from there.
    private static final NodeId OUTSIDER = NodeId.nodeId("core-0").unwrap();
    private static final Set<NodeId> ROSTER = Set.of(SELF, N2, N3);
    private static final long TERM = 7L;
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, TERM);
    private static final long SELF_TOKEN = 0x5E1FL;
    private static final Map<NodeId, Long> PEER_TOKENS = Map.of(N2, 0x22L, N3, 0x33L);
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

    // -- (e) batch contents ----------------------------------------------------------------------------------------
    @Test
    void genesis_commitsOneTransaction_ofExactlyTheRosterActiveAtEpochOneWithLiveTokensAndNoOptionals() {
        var mutations = genesisMutations(ready());

        assertThat(mutations).extracting(KVCommand.Mutation::key)
                             .as("exactly the Rabia epoch-0 roster, never the counted cores")
                             .containsExactlyInAnyOrder(key(SELF), key(N2), key(N3));
        assertThat(mutations).allSatisfy(mutation -> assertThat(mutation.expected()).as("a genesis CAS expects no row")
                                                                                     .isEqualTo(none()));
        assertThat(valueOf(mutations, SELF)).isEqualTo(some(expected(SELF_TOKEN)));
        assertThat(valueOf(mutations, N2)).isEqualTo(some(expected(0x22L)));
        assertThat(valueOf(mutations, N3)).isEqualTo(some(expected(0x33L)));
    }

    // -- (b) each gate false: no commit; a later true gate commits (fairness) -----------------------------------
    @Test
    void gateA_aNodeThatDoesNotHoldLeaderValue_commitsNothing_untilItHoldsIt() {
        var m = ready();

        m.leader = some(LeaderValue.leaderValue(N2, TERM));
        m.membership = MembershipSlice.emptySlice()
                                      .withLeader(m.leader);

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("gate (a) false")
                                                                     .isEmpty();

        Lifecycle.onLeader(m, ctx(), LEADER);

        assertThat(submits(m)).as("gate (a) true on the leader change: attempted again and committed")
                              .hasSize(1);
    }

    @Test
    void gateB_aCommittedRecord_holdsGenesisBack() {
        var m = ready();

        m.membership = MembershipSlice.emptySlice()
                                      .withCommitted(N2, expected(0x22L))
                                      .withLeader(some(LEADER));

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("gate (b) false: the slice holds a NodeRecordKey")
                                                                     .isEmpty();
    }

    @Test
    void gateC_aRabiaConfigurationPastEpochZero_commitsNothing_untilTheRosterIsEpochZero() {
        var m = ready();

        m.seams = m.seams.withRabiaVoters(some(voters(1L)));

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("gate (c) false: epoch 1 is never a genesis roster")
                                                                     .isEmpty();

        Lifecycle.onSeams(m, ctx(), m.seams.withRabiaVoters(some(voters(0L))));

        assertThat(submits(m)).as("gate (c) true on the seams refresh: committed")
                              .hasSize(1);
    }

    @Test
    void gateC_noInstalledRabiaConfiguration_commitsNothing() {
        var m = ready();

        m.seams = m.seams.withRabiaVoters(none());

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("genesis pending in Rabia: no roster to read")
                                                                     .isEmpty();
    }

    @Test
    void gateD_aRosterMemberWithNoLiveBootToken_commitsNothing_untilItsTokenIsKnown() {
        var m = ready();

        m.admissions = PMap.empty(m.scans);
        m.admissions = m.admissions.put(N2, admission(0x22L));

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("gate (d) false: no live token for %s", N3)
                                                                     .isEmpty();

        Handlers.handle(m, ctx(), new ClusterInput.ProcessKnown(N3, 0x33L));

        assertThat(submits(m)).as("gate (d) true once the token is known: committed")
                              .hasSize(1);
    }

    // -- (a) once only, by the fence ------------------------------------------------------------------------------
    @Test
    void aConcurrentSecondAttempt_isRefusedByTheFence_andTheRecordsAreUnchanged() {
        commitLeader();
        var first = genesisTransaction(ready());
        var second = genesisTransaction(ready());

        assertThat(apply(first).accepted()).as("the first genesis commits")
                                          .isTrue();

        var refused = apply(second);

        assertThat(refused.accepted()).as("a concurrent attempt built from the same pre-genesis view commits nothing")
                                      .isFalse();
        assertThat(refused.refusal()
                          .map(KVCommand.Refusal::kind)).isEqualTo(some(KVCommand.RefusalKind.EXPECTED));
        assertThat(store.get(key(SELF))).isEqualTo(some(expected(SELF_TOKEN)));
        assertThat(store.get(key(N2))).isEqualTo(some(expected(0x22L)));
        assertThat(store.get(key(N3))).isEqualTo(some(expected(0x33L)));
    }

    @Test
    void aSecondAttemptAfterTheRecordsCommitted_submitsNothing() {
        var m = ready();

        m.membership = m.membership.withCommitted(SELF, expected(SELF_TOKEN))
                        .withCommitted(N2, expected(0x22L))
                        .withCommitted(N3, expected(0x33L));

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).isEmpty();
        assertThat(m.membership.state()
                               .leaderReady()).as("the committed genesis records make the LeaderValue holder ready")
                                              .isTrue();
    }

    // -- (d) the LeaderValue holder is not min(agreeSet) ---------------------------------------------------------
    @Test
    void theLeaderValueHolderNotTheLeastRosterMember_commitsGenesis_andStampsItsOwnTerm() {
        var state = MembershipSlice.emptySlice()
                                   .withLeader(some(LEADER))
                                   .state();
        var tokens = Map.of(SELF, SELF_TOKEN, N2, 0x22L, N3, 0x33L);
        var next = NodeLifecycle.step(state,
                                      Input.GenesisAttempt.genesisAttempt(SELF, 0L, ROSTER, tokens, MembershipSlice.GLOBAL_RING))
                                .state();

        assertThat(ROSTER.stream()
                         .map(NodeId::id)
                         .sorted()
                         .findFirst()).as("FIXTURE: the holder is not min(agreeSet)")
                                      .isNotEqualTo(Optional.of(SELF.id()));
        assertThat(next.committedVoters()).isEqualTo(ROSTER);
        assertThat(next.records()
                       .values()).extracting(NodeRecord::term)
                                 .as("the holder writes its own term")
                                 .containsOnly(TERM);
        assertThat(next.leaderReady()).isTrue();
        commitLeader();
        assertThat(apply(genesisTransaction(ready())).accepted()).as("the KV takes the holder's genesis")
                                                                 .isTrue();
    }

    // -- (f) a refused or lost batch is attempted again ----------------------------------------------------------
    @Test
    void aLostFirstBatch_isAttemptedAgainOnTheNextTick_andCommits() {
        commitLeader();
        var m = ready();

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("the first batch, lost on the way")
                                                                     .hasSize(1);
        assertThat(store.get(key(SELF))).isEqualTo(none());

        Lifecycle.onTimer(m, ctx(), TimerId.timerId(TimerId.Kind.TICK));

        var retried = submits(m);

        assertThat(retried).as("the tick attempts genesis again")
                           .hasSize(1);
        assertThat(apply(retried.getFirst()
                                .transaction()).accepted()).isTrue();
        assertThat(store.get(key(N3))).isEqualTo(some(expected(0x33L)));
    }

    @Test
    void aRefusedFirstBatch_isAttemptedAgainOnTheNextTick_andCommits() {
        // The earlier view: the LeaderValue fence admits only a later view sequence, so the holder's commit below supersedes it.
        commitLeader(LeaderValue.leaderValue(N2, TERM - 1));
        var m = ready();

        assertThat(apply(genesisTransaction(m)).accepted()).as("refused: the committed leader is another node")
                                                           .isFalse();

        commitLeader();
        Lifecycle.onTimer(m, ctx(), TimerId.timerId(TimerId.Kind.TICK));

        var retried = submits(m);

        assertThat(retried).as("the tick attempts genesis again after the refusal")
                           .hasSize(1);
        assertThat(apply(retried.getFirst()
                                .transaction()).accepted()).isTrue();
    }

    /// F2: the model's `ringEpoch' = 1` happens once; an attempt that commits nothing must not move the in-process epoch past 1.
    @Test
    void theGlobalRingEpoch_staysOne_acrossALostAttempt_anAttemptInsideTheCommitWindow_andARefusedRetry() {
        commitLeader(LeaderValue.leaderValue(N2, TERM - 1));
        var m = ready();

        assertThat(submits(MembershipSlice.attemptGenesis(m, ctx()))).as("the first batch, lost on the way")
                                                                     .hasSize(1);
        assertThat(ringEpoch(m)).as("the first attempt sets the GLOBAL ring epoch to 1")
                                .isEqualTo(1L);

        Lifecycle.onTimer(m, ctx(), TimerId.timerId(TimerId.Kind.TICK));

        var inWindow = submits(m);

        assertThat(inWindow).as("the tick attempts genesis inside the commit window")
                            .hasSize(1);
        assertThat(ringEpoch(m)).as("an attempt inside the commit window (nothing committed yet) leaves it at 1")
                                .isEqualTo(1L);
        assertThat(apply(inWindow.getFirst()
                                 .transaction()).accepted()).as("refused: the committed leader is another node")
                                                            .isFalse();

        Lifecycle.onTimer(m, ctx(), TimerId.timerId(TimerId.Kind.TICK));

        assertThat(submits(m)).as("the tick attempts genesis again after the refusal")
                              .hasSize(1);
        assertThat(ringEpoch(m)).as("a retry after the refusal leaves it at 1")
                                .isEqualTo(1L);
    }

    @Test
    void everyActivation_attemptsGenesis() {
        var snapshot = ClusterInput.Snapshot.snapshot(List.of(),
                                                      seams(0L),
                                                      Map.of(N2, admission(0x22L), N3, admission(0x33L)),
                                                      some(LEADER),
                                                      ClusterInput.DeadSet.NONE);
        var m = Lifecycle.rebuild(ctx(), 1L, snapshot);

        assertThat(submits(m)).as("the Rebuild of an activation attempts genesis")
                              .hasSize(1);
    }

    // -- fixtures --------------------------------------------------------------------------------------------------
    /// A leader model with every gate true: it holds LeaderValue, no committed record, an epoch-0 roster and every peer token.
    private static ClusterModel ready() {
        var m = new ClusterModel();

        m.leader = some(LEADER);
        m.membership = MembershipSlice.emptySlice()
                                      .withLeader(some(LEADER));
        m.seams = seams(0L);
        PEER_TOKENS.forEach((node, token) -> m.admissions = m.admissions.put(node, admission(token)));

        return m;
    }

    private static long ringEpoch(ClusterModel m) {
        return m.membership.state()
                           .ringEpochOf(MembershipSlice.GLOBAL_RING);
    }

    private static Seams seams(long epoch) {
        return Seams.UNWIRED.withCountedCores(Set.of(SELF, N2, N3, OUTSIDER))
                    .withCoreRoleMembers(Set.of(SELF, N2, N3, OUTSIDER))
                    .withRabiaVoters(some(voters(epoch)));
    }

    private static VoterConfiguration voters(long epoch) {
        return VoterConfiguration.voterConfiguration(epoch, List.of(N2, N3, SELF))
                                 .unwrap();
    }

    private static Admission admission(long token) {
        return Admission.admission(new ProcessIncarnation(1L, token));
    }

    private List<KVCommand.Mutation<AetherKey, AetherValue>> genesisMutations(ClusterModel m) {
        return genesisTransaction(m).mutations();
    }

    private static KVCommand.LeaderTransaction<AetherKey, AetherValue> genesisTransaction(ClusterModel m) {
        var submits = submits(MembershipSlice.attemptGenesis(m, ctx()));

        assertThat(submits).as("one genesis transaction")
                           .hasSize(1);

        return submits.getFirst()
                      .transaction();
    }

    private static List<ClusterEffect.Submit> submits(ClusterModel m) {
        var ctx = ctx();

        Outbox.flush(m, ctx, false);

        return ctx.effects()
                  .stream()
                  .filter(ClusterEffect.Submit.class::isInstance)
                  .map(ClusterEffect.Submit.class::cast)
                  .filter(submit -> submit.kind() == ClusterModel.SubmitKind.MEMBERSHIP)
                  .toList();
    }

    private static Ctx ctx() {
        return new Ctx(Settings.settings(SELF, DeploymentAtomicity.ALL_OR_NOTHING, Set.of(), bounds())
                               .withProcess(new ProcessIncarnation(1L, SELF_TOKEN)),
                       NOW,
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

    private static AetherKey key(NodeId node) {
        return NodeRecordKey.nodeRecordKey(node);
    }

    private static Option<AetherValue> valueOf(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations, NodeId node) {
        return mutations.stream()
                        .filter(mutation -> mutation.key()
                                                    .equals(key(node)))
                        .findFirst()
                        .map(KVCommand.Mutation::replacement)
                        .orElse(none());
    }

    /// The genesis row: ACTIVE, recordEpoch 1, role CORE, the live boot token, every optional none, entered at `NOW`.
    private static NodeRecordValue expected(long token) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.ACTIVE,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(token)),
                                               none(),
                                               none(),
                                               none(),
                                               NOW,
                                               0,
                                               none());
    }

    private void commitLeader() {
        commitLeader(LEADER);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(LeaderValue leader) {
        var raw = (KVStore) store;

        raw.processCommitted(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, leader))), ++slot);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private KVCommand.TransactionResult apply(KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction) {
        var raw = (KVStore) store;

        return (KVCommand.TransactionResult) ((List<Object>) raw.processCommitted(raw.createBatch(List.of(transaction)),
                                                                                  ++slot)).getFirst();
    }
}
