// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.ClusterTestPorts;
import org.pragmatica.aether.node.HermeticStorage;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4232 (enforcer 2, C-4232-1): a stop whose KV backup flush never resolves settles inside the node's declared stop budget ([AetherNode#STOP_BUDGET]), which Ember's and `Main`'s bounds derive from. The flush is
/// stood in by holding the backup worker on a latch the test releases itself (no sleep injects the delay): the stop's flush
/// is queued behind it and cannot run, so only the flush's own bound ([AetherNode#BACKUP_STOP_FLUSH_BOUND]) ends the wait.
class AetherNodeStopBackupWedgeBootTest {
    @TempDir
    Path tempDir;

    private AetherNode node;
    private final CountDownLatch workerHeld = new CountDownLatch(1);
    private final CompletableFuture<ProcessHandle> gitNeverExits = new CompletableFuture<>();

    @AfterEach
    void tearDown() {
        workerHeld.countDown();
        gitNeverExits.complete(null);
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withABackupFlushThatNeverResolves_settlesWithinTheDeclaredStopBudget() {
        bootAndStart();
        holdBackupWorker();

        var startedAt = System.nanoTime();
        var result = node.stop().await(timeSpan(100).seconds());
        var tookNanos = System.nanoTime() - startedAt;

        assertThat(result.isSuccess()).as("the stop completes, with the flush reported lost: %s", result).isTrue();
        assertThat(tookNanos).as("control: the stop waited out the flush bound, took %d ms", tookNanos / 1_000_000L)
                             .isGreaterThanOrEqualTo(AetherNode.BACKUP_STOP_FLUSH_BOUND.nanos());
        assertThat(tookNanos).as("the stop settled within the declared stop budget %s, took %d ms", AetherNode.STOP_BUDGET, tookNanos / 1_000_000L)
                             .isLessThanOrEqualTo(AetherNode.STOP_BUDGET.nanos());
    }

    /// #4232 (C-4232-STOP, M-2): the backup stop is the flush AND the reap behind it, which kills the git trees still in flight for up to the repository's
    /// own 60 s command bound. A git tree that cannot be killed is stood in by a registered process that never exits; only the stage's bound at the call
    /// site ends the stop's wait for it.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withABackupGitThatCannotBeKilled_settlesWithinTheDeclaredStopBudget() throws Exception {
        bootAndStart();
        registerGitThatNeverExits();

        var startedAt = System.nanoTime();
        var result = node.stop().await(timeSpan(100).seconds());
        var tookNanos = System.nanoTime() - startedAt;

        assertThat(result.isSuccess()).as("the stop completes, with the backup reported: %s", result).isTrue();
        assertThat(tookNanos).as("the stop settled within the declared stop budget %s, took %d ms", AetherNode.STOP_BUDGET, tookNanos / 1_000_000L)
                             .isLessThanOrEqualTo(AetherNode.STOP_BUDGET.nanos());
    }

    /// #4259, tripwire for the residual: a git that cannot be killed is still running after the stop, and the stop says so before it completes. The reap
    /// ends at its own bound ([AetherNode#BACKUP_STOP_REAP_BOUND]) and leaves the report beside the repository, so a process that exits right after the
    /// stop has told the operator that a push may still land. If the git is dead after the stop, the residual is gone: correct the comment of
    /// [AetherNode#STOP_BUDGET] and this test.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withABackupGitThatCannotBeKilled_leavesItRunning_andHasReportedItWhenTheStopCompletes() throws Exception {
        bootAndStart();
        registerGitThatNeverExits();

        var stopFlushFailure = tempDir.resolve("backups").resolve("kv-backup.stop-flush-failed");

        assertThat(stopFlushFailure).as("control: no stop-time failure is reported before the stop").doesNotExist();
        node.stop().await(timeSpan(100).seconds()).onFailure(cause -> fail("the stop must complete: " + cause.message()));

        assertThat(gitNeverExits).as("the unkillable git outlives the stop").isNotDone();
        assertThat(stopFlushFailure).as("the stop reported the git still running before it completed")
                                    .content()
                                    .contains("still running " + AetherNode.BACKUP_STOP_REAP_BOUND.millis() + " ms after the stop");
    }

    private void registerGitThatNeverExits() throws Exception {
        var neverEnds = Mockito.mock(ProcessBuilder.class);

        Mockito.doReturn(GitProcessesTest.undying(gitNeverExits)).when(neverEnds).start();
        node.kvBackupService()
            .unwrap()
            .repository()
            .processes()
            .start(neverEnds)
            .unwrap();
    }

    private void holdBackupWorker() {
        node.kvBackupService()
            .unwrap()
            .onWorker(this::heldUntilReleased);
    }

    private Result<Unit> heldUntilReleased() {
        return Result.lift(Causes::fromThrowable, this::awaitRelease);
    }

    private Unit awaitRelease() throws InterruptedException {
        workerHeld.await();

        return Unit.unit();
    }

    private void bootAndStart() {
        node = AetherNode.aetherNode(config(), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(timeSpan(30).seconds()).onFailure(cause -> fail("start must succeed: " + cause.message()));
    }

    private AetherNodeConfig config() {
        var self = NodeId.nodeId("stop-backup-wedge-boot-test").unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                                .self(self)
                                .coreNodes(List.of(selfInfo))
                                .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                .sliceConfig(SliceConfig.sliceConfig())
                                .artifactRepo(DHTConfig.FULL)
                                .coreMax(1)
                                .appHttp(AppHttpConfig.appHttpConfig())
                                .tls(Option.none())
                                .quicTls(TlsConfig.selfSignedMutual())
                                .certificateProvider(Option.none())
                                .configProvider(Option.some(ConfigurationProvider.builder().build()))
                                .environment(Option.none())
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(HermeticStorage.nodeStorageIn(tempDir, false))
                                .backupConfig(BackupConfig.backupConfig(true,
                                                                        tempDir.resolve("backups").toString(),
                                                                        "",
                                                                        BackupConfig.RestoreMode.AUTO))
                                .build();
    }
}
