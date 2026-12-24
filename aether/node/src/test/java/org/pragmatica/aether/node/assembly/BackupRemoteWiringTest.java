// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.BackupConfig.RestoreMode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.backup.BackupWarning;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.RemoteBackup;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// The wiring of the leader's write of "is a remote backup configured" (#2981): the setting that `ClusterBootstrapAssembly.bootstrapRegistrars`
/// derives from the node's own `[backup]` is the one a gained leadership commits, on a node without `[backup]` too, and a committed setting reaches
/// the warning of a node that has another one.
class BackupRemoteWiringTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();

    private static final String REMOTE_URL = "ssh://git@backup.example/kv.git";

    @TempDir
    Path backupPath;

    private final MessageRouter.MutableRouter router = MessageRouter.mutable();
    private final KVStore<AetherKey, AetherValue> kvStore = store(router);

    @Test
    void leaderWithoutABackup_commitsNoRemote() {
        assertThat(settingCommittedUnder(Option.none())).isEqualTo(RemoteBackup.NO_REMOTE);
    }

    @Test
    void leaderWithALocalBackupOnly_commitsNoRemote() {
        assertThat(settingCommittedUnder(Option.some(backup(true, "")))).isEqualTo(RemoteBackup.NO_REMOTE);
    }

    @Test
    void leaderWithADisabledBackup_commitsNoRemote_evenWhenItNamesARemote() {
        assertThat(settingCommittedUnder(Option.some(backup(false, REMOTE_URL)))).isEqualTo(RemoteBackup.NO_REMOTE);
    }

    @Test
    void leaderWithARemoteBackup_commitsRemote() {
        assertThat(settingCommittedUnder(Option.some(backup(true, REMOTE_URL)))).isEqualTo(RemoteBackup.REMOTE);
    }

    /// The setting is committed after this follower saw its leader, so only the commit itself can bring the warning.
    @Test
    void followerWithoutABackup_warns_whenARemoteIsCommittedAfterItSawItsLeader() {
        commitLeader(OTHER);
        var routes = new ArrayList<MessageRouter.Entry<?>>();

        ClusterBootstrapAssembly.bootstrapRegistrars(inputs(config(Option.none()), routes));
        routeValuePuts(routes);

        try (var capture = LogCapture.capture(BackupWarning.class.getName(), Level.WARN, false)) {
            backupRemoteConsumer(routes).accept(new LeaderChange(Option.some(OTHER), false));
            assertThat(settingWarnings(capture)).as("nothing is committed yet").isEmpty();

            commitRemote(OTHER);

            assertThat(settingWarnings(capture)).hasSize(1);
        }
    }

    private static List<String> settingWarnings(LogCapture capture) {
        return capture.messages()
                      .stream()
                      .filter(message -> message.contains(BackupWarning.Code.BACKUP_REMOTE_SETTING_DIFFERS.name()))
                      .toList();
    }

    /// Connects the assembled `ValuePut` routes to the store, as the node's router does.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void routeValuePuts(List<MessageRouter.Entry<?>> routes) {
        routes.stream()
              .flatMap(entry -> entry.entries())
              .filter(tuple -> tuple.first() == ValuePut.class)
              .forEach(tuple -> router.addRoute(ValuePut.class, (Consumer) tuple.last()));
    }

    private void commitRemote(NodeId leader) {
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                      Option.none(),
                                                                      Option.some(BackupRemoteValue.backupRemoteValue(BackupRemoteState.REMOTE)));

        applyToStore(List.of(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                                     "tx-of-another-leader",
                                                                                     LeaderValue.leaderValue(leader, 1L),
                                                                                     List.of(),
                                                                                     List.of(mutation))));
        assertThat(RemoteBackup.remoteBackup(kvStore)).as("precondition: the setting commits").isEqualTo(RemoteBackup.REMOTE);
    }

    private BackupConfig backup(boolean enabled, String remote) {
        return BackupConfig.backupConfig(enabled, backupPath.toString(), remote, RestoreMode.AUTO);
    }

    private RemoteBackup settingCommittedUnder(Option<BackupConfig> backup) {
        commitLeader(SELF);
        var routes = new ArrayList<MessageRouter.Entry<?>>();

        ClusterBootstrapAssembly.bootstrapRegistrars(inputs(config(backup), routes));
        assertThat(RemoteBackup.remoteBackup(kvStore)).as("precondition: nothing is committed before a leadership")
                  .isEqualTo(RemoteBackup.ABSENT);
        backupRemoteConsumer(routes).accept(new LeaderChange(Option.some(SELF), true));
        await().atMost(5, SECONDS).until(() -> RemoteBackup.remoteBackup(kvStore) != RemoteBackup.ABSENT);

        return RemoteBackup.remoteBackup(kvStore);
    }

    private static AetherNodeConfig config(Option<BackupConfig> backup) {
        var config = mock(AetherNodeConfig.class);

        when(config.self()).thenReturn(SELF);
        when(config.deploymentEngine()).thenReturn(DeploymentEngine.FSM2);
        when(config.clusterSecret()).thenReturn(Option.none());
        when(config.backupConfig()).thenReturn(backup);

        return config;
    }

    private ClusterBootstrapAssembly.BootstrapRegistrarsInputs inputs(AetherNodeConfig config,
                                                                      ArrayList<MessageRouter.Entry<?>> routes) {
        return new ClusterBootstrapAssembly.BootstrapRegistrarsInputs(config,
                                                                      kvStore,
                                                                      mock(SliceCodec.class),
                                                                      () -> true,
                                                                      this::applyToStore,
                                                                      OperatorWarningSink.handingOffTo(_ -> {}),
                                                                      routes);
    }

    private Promise<List<Object>> applyToStore(List<KVCommand<AetherKey>> commands) {
        kvStore.process(kvStore.createBatch(commands));

        return Promise.success(List.of());
    }

    /// Registration order in `bootstrapRegistrars`: the remote backup setting is second to last, the restore coordinator is last.
    @SuppressWarnings("unchecked")
    private static Consumer<LeaderChange> backupRemoteConsumer(List<MessageRouter.Entry<?>> routes) {
        var consumers = routes.stream()
                              .flatMap(entry -> entry.entries())
                              .filter(tuple -> tuple.first() == LeaderChange.class)
                              .map(tuple -> (Consumer<LeaderChange>) tuple.last())
                              .toList();

        return consumers.get(consumers.size() - 2);
    }

    /// A `LeaderKey` is not an `AetherKey`, so the batch is raw.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId leader) {
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LeaderValue.leaderValue(leader, 1L)))));
    }

    /// A batch is named by its encoded commands, so the serializer has to answer; nothing is read back.
    private static KVStore<AetherKey, AetherValue> store(MessageRouter router) {
        return new KVStore<>(router,
                             new Serializer() {
                                 @Override
                                 public <T> void write(ByteBuf buffer, T value) {}
                             },
                             mock(Deserializer.class));
    }
}
