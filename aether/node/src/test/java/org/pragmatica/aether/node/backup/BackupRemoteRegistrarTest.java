// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.pragmatica.aether.node.backup.BackupWarning.Code;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.aether.slice.kvstore.RemoteBackup;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The leader's write of "is a remote backup configured" (#2981), against a real [KVStore] applier.
///
/// Invariant: a leader writes only over an absent key, or "remote" over "no remote"; it submits nothing over "remote". Enforcer: the settled check of
/// [BackupRemoteRegistrar]. The applier refuses the wrong writes as well, so these tests count what was SUBMITTED, not only what is committed.
class BackupRemoteRegistrarTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();
    private static final BackupRemoteValue REMOTE = BackupRemoteValue.backupRemoteValue(BackupRemoteState.REMOTE);
    private static final BackupRemoteValue NO_REMOTE = BackupRemoteValue.backupRemoteValue(BackupRemoteState.NO_REMOTE);
    private static final BackupRemoteValue UNKNOWN = BackupRemoteValue.backupRemoteValue(BackupRemoteState.UNKNOWN);

    private final List<KVCommand<AetherKey>> submitted = new ArrayList<>();
    private final List<BackupWarning> warnings = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<TimeSpan> delays = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private long view;

    @BeforeEach
    void setUp() {
        kvStore = storeInstalling(Map.of());
        commitLeader(SELF);
    }

    @Test
    void absentKey_getsTheSettingOfTheLeader_withARemote() {
        lead(registrar(true));

        assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.REMOTE);
        assertThat(submitted).hasSize(1);
        assertThat(warnings).isEmpty();
        assertThat(scheduled).isEmpty();
    }

    @Test
    void absentKey_getsTheSettingOfTheLeader_withoutARemote() {
        lead(registrar(false));

        assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.NO_REMOTE);
        assertThat(submitted).hasSize(1);
        assertThat(warnings).isEmpty();
        assertThat(scheduled).isEmpty();
    }

    @Test
    void noRemote_isTurnedIntoRemote_byALeaderWithARemote_withoutAWarning() {
        commitSetting(NO_REMOTE);
        var registrar = registrar(true);

        lead(registrar);

        assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.REMOTE);
        assertThat(submitted).hasSize(1);
        assertThat(warnings).isEmpty();
    }

    /// The applier would refuse the write; the leader must not even submit it.
    @Test
    void remote_isKept_byALeaderWithoutARemote_whichWarnsAndSubmitsNothing() {
        commitSetting(REMOTE);

        lead(registrar(false));

        assertThat(submitted).isEmpty();
        assertThat(kvStore.get(BackupRemoteKey.INSTANCE)).isEqualTo(Option.some(REMOTE));
        assertThat(scheduled).as("a kept setting is settled, not retried").isEmpty();
        assertWarnedOnce();
    }

    @Test
    void remote_isNotWrittenAgain_byALeaderWithARemote() {
        commitSetting(REMOTE);

        lead(registrar(true));

        assertThat(submitted).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    void noRemote_isNotWrittenAgain_byALeaderWithoutARemote() {
        commitSetting(NO_REMOTE);

        lead(registrar(false));

        assertThat(submitted).isEmpty();
        assertThat(warnings).isEmpty();
    }

    /// A state this build does not know may stand for a remote: it reads as absent, yet "no remote" is not written over it.
    @Test
    void unreadableSetting_isLeftAlone_withoutARemote_andReplaced_withOne() {
        kvStore = storeInstalling(Map.of(BackupRemoteKey.INSTANCE, UNKNOWN));
        assertThat(kvStore.restoreSnapshot(new byte[0]).unwrap()).as("precondition: the snapshot installs").isEqualTo(Unit.unit());
        commitLeader(SELF);

        lead(registrar(false));

        assertThat(submitted).isEmpty();
        assertThat(kvStore.get(BackupRemoteKey.INSTANCE)).isEqualTo(Option.some(UNKNOWN));

        lead(registrar(true));

        assertThat(kvStore.get(BackupRemoteKey.INSTANCE)).isEqualTo(Option.some(REMOTE));
    }

    /// Another leader's "remote" lands between the read and the transaction: the transaction expects an absent key and is refused.
    @Test
    void settingCommittedDuringThePass_isKept_andTheLeaderWarns() {
        var registrar = registrar(false, commands -> {
            commitSetting(REMOTE);

            return applyToStore(commands);
        });

        lead(registrar);

        assertThat(submitted).hasSize(1);
        assertThat(kvStore.get(BackupRemoteKey.INSTANCE)).isEqualTo(Option.some(REMOTE));
        assertThat(scheduled).isEmpty();
        assertWarnedOnce();
    }

    @Test
    void failedCommits_areRetried_withGrowingDelays_untilOneLands() {
        var registrar = registrar(true, commands -> submitted.size() < 9
                                                    ? countedFailure(commands)
                                                    : applyToStore(commands));

        lead(registrar);
        while (!scheduled.isEmpty()) {
            assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.ABSENT);
            scheduled.removeFirst().run();
        }

        assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.REMOTE);
        assertThat(submitted).hasSize(10);
        assertThat(delays.stream().map(TimeSpan::millis).toList()).containsExactly(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L);
        assertThat(submitted.stream().map(BackupRemoteRegistrarTest::transactionId).distinct()).as("every pass has its own transaction id").hasSize(10);
    }

    /// The applier completes a refused transaction, so a completed one is not proof.
    @Test
    void completedButNotCommitted_isRetried() {
        lead(registrar(true, _ -> Promise.success(List.of())));

        assertThat(scheduled).hasSize(1);
    }

    @Test
    void lostLeadership_stopsTheRetries() {
        var registrar = registrar(true, this::countedFailure);

        lead(registrar);
        assertThat(submitted).hasSize(1);
        assertThat(scheduled).hasSize(1);

        follow(registrar);
        scheduled.removeFirst().run();

        assertThat(submitted).as("the retry fired after leadership was lost").hasSize(1);
        assertThat(scheduled).isEmpty();
    }

    /// Nothing latches for good: a leader without a remote can have written the key between two leaderships of this node.
    @Test
    void everyLeadership_runsAPass() {
        var registrar = registrar(true, this::countedFailure);

        lead(registrar);
        follow(registrar);
        lead(registrar);

        assertThat(submitted).hasSize(2);
    }

    @Test
    void nothingIsSubmitted_whileTheCommittedLeaderIsAnotherNode_andThePassIsRetried() {
        commitLeader(OTHER);
        lead(registrar(true));

        assertThat(submitted).isEmpty();
        assertThat(scheduled).hasSize(1);

        commitLeader(SELF);
        scheduled.removeFirst().run();

        assertThat(RemoteBackup.remoteBackup(kvStore)).isEqualTo(RemoteBackup.REMOTE);
    }

    @Test
    void follower_warnsOncePerCommittedAnswer_andSubmitsNothing() {
        var registrar = registrar(true);

        follow(registrar);
        assertThat(warnings).as("nothing is committed yet").isEmpty();

        commitSetting(NO_REMOTE);
        registrar.onValuePut(put(NO_REMOTE));
        registrar.onValuePut(put(NO_REMOTE));

        assertWarnedOnce();
        assertThat(submitted).isEmpty();
    }

    @Test
    void follower_withoutARemote_warnsAboutACommittedRemote_onceMoreUnderTheNextLeader() {
        var registrar = registrar(false);

        commitSetting(REMOTE);
        registrar.onValuePut(put(REMOTE));
        assertWarnedOnce();

        follow(registrar);
        registrar.onValuePut(put(REMOTE));
        assertThat(warnings).hasSize(2);
    }

    /// The loss of a leader and the election of the next are two changes; only the second starts a leadership.
    @Test
    void lossOfTheLeader_doesNotWarn_andTheNextLeadershipWarnsOnce() {
        var registrar = registrar(false);

        commitSetting(REMOTE);
        follow(registrar);
        assertThat(warnings).hasSize(1);

        loseLeader(registrar);
        registrar.onValuePut(put(REMOTE));
        assertThat(warnings).as("no leadership started, and a snapshot install repeats the setting").hasSize(1);

        follow(registrar);
        registrar.onValuePut(put(REMOTE));
        assertThat(warnings).hasSize(2);
    }

    /// A leader with a remote does not warn about "no remote" while it replaces it, and neither does the end of its leadership.
    @Test
    void lossOfTheOwnLeadership_stopsTheRetries_withoutAWarning() {
        commitSetting(NO_REMOTE);
        var registrar = registrar(true, this::countedFailure);

        lead(registrar);
        loseLeader(registrar);
        scheduled.removeFirst().run();

        assertThat(submitted).as("the retry fired after leadership was lost").hasSize(1);
        assertThat(warnings).isEmpty();
    }

    /// A node that hands leadership to another one before "no remote" is replaced is a follower of that setting, and warns at that change.
    @Test
    void lossOfTheOwnLeadership_toAnotherNode_whileNoRemoteStands_warnsOnce() {
        commitSetting(NO_REMOTE);
        var registrar = registrar(true, this::countedFailure);

        lead(registrar);
        assertThat(submitted).as("precondition: the replacement was submitted and did not land").hasSize(1);
        assertThat(warnings).isEmpty();

        commitLeader(OTHER);
        follow(registrar);

        assertWarnedOnce();
    }

    @Test
    void follower_withTheCommittedSetting_doesNotWarn() {
        commitSetting(REMOTE);
        var registrar = registrar(true);

        follow(registrar);
        registrar.onValuePut(put(REMOTE));

        assertThat(warnings).isEmpty();
    }

    @Test
    void putOfAnotherKey_isIgnored() {
        commitSetting(REMOTE);

        registrar(false).onValuePut(new ValuePut<>(new KVCommand.Put<>(LeaderKey.INSTANCE, LeaderValue.leaderValue(OTHER, 2L)), Option.none()));

        assertThat(warnings).isEmpty();
    }

    private void assertWarnedOnce() {
        assertThat(warnings).hasSize(1);
        assertThat(warnings.getFirst().code()).isEqualTo(Code.BACKUP_REMOTE_SETTING_DIFFERS);
        assertThat(warnings.getFirst().detail()).as("both settings are named").contains("(REMOTE)", "(NO_REMOTE)");
    }

    private BackupRemoteRegistrar registrar(boolean hasRemote) {
        return registrar(hasRemote, this::applyToStore);
    }

    private BackupRemoteRegistrar registrar(boolean hasRemote, Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier) {
        return BackupRemoteRegistrar.backupRemoteRegistrar(SELF, kvStore, applier, hasRemote, warnings::add, this::capture);
    }

    private static void lead(BackupRemoteRegistrar registrar) {
        registrar.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
    }

    private static void follow(BackupRemoteRegistrar registrar) {
        registrar.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
    }

    private static void loseLeader(BackupRemoteRegistrar registrar) {
        registrar.onLeaderChange(LeaderNotification.leaderChange(Option.none(), false));
    }

    private Promise<List<Object>> applyToStore(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);
        kvStore.process(kvStore.createBatch(commands));

        return Promise.success(List.of());
    }

    private Promise<List<Object>> countedFailure(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Causes.cause("not quorate").promise();
    }

    private ScheduledFuture<?> capture(Runnable runnable, TimeSpan delay) {
        scheduled.add(runnable);
        delays.add(delay);

        return new NeverFires();
    }

    private static String transactionId(KVCommand<AetherKey> command) {
        return ((KVCommand.LeaderTransaction<?, ?>) command).transactionId();
    }

    private static ValuePut<AetherKey, AetherValue> put(BackupRemoteValue value) {
        return new ValuePut<>(new KVCommand.Put<>(BackupRemoteKey.INSTANCE, value), Option.none());
    }

    /// The setting as another leader committed it, not counted as submitted by the node under test.
    private void commitSetting(BackupRemoteValue value) {
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                              "tx-of-another-leader-" + value.state(),
                                                                              kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap(),
                                                                              List.of(),
                                                                              List.of(new KVCommand.Mutation<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                                                                                     kvStore.get(BackupRemoteKey.INSTANCE),
                                                                                                                                     Option.some(value))));

        kvStore.process(kvStore.createBatch(List.<KVCommand<AetherKey>> of(command)));
        assertThat(kvStore.get(BackupRemoteKey.INSTANCE)).as("precondition: the setting commits").isEqualTo(Option.some(value));
    }

    /// A `LeaderKey` is not an `AetherKey`, so the batch is raw. Every leader has a later view than the one before.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId node) {
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LeaderValue.leaderValue(node, ++view)))));
        assertThat(kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).map(LeaderValue::leader)).as("precondition: the leader commits").isEqualTo(Option.some(node));
    }

    private static KVStore<AetherKey, AetherValue> storeInstalling(Map<AetherKey, AetherValue> snapshot) {
        return new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @SuppressWarnings("unchecked")
            @Override
            public <T> T read(ByteBuf buffer) {
                return (T) snapshot;
            }
        });
    }

    private static final class NeverFires extends CompletableFuture<Object> implements ScheduledFuture<Object> {
        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }
}
