// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import org.pragmatica.aether.config.BackupConfig.RestoreMode;
import org.pragmatica.aether.slice.kvstore.RemoteBackup;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #2981 — the remote backup setting on real nodes booted through the production assembly: the elected leader commits it from its
/// own `[backup]`, and every node reads the same committed value. No `[backup]` reads [RemoteBackup#NO_REMOTE]; `[backup]` with a
/// remote reads [RemoteBackup#REMOTE].
///
/// With the leader write not routed at boot, every node keeps reading [RemoteBackup#ABSENT] and both tests fail.
@PortBudget
class EmberRemoteBackupSettingTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final Duration SETTING_BUDGET = Duration.ofSeconds(90);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final String PREFIX = "rbs";

    @TempDir
    Path temp;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(420)
    void noBackupSection_everyNodeReadsNoRemote() {
        startCluster(_ -> Unit.unit());
        assertEveryNodeReads(RemoteBackup.NO_REMOTE);
    }

    @Test
    @Timeout(420)
    void backupSectionWithRemote_everyNodeReadsRemote() {
        var remote = temp.resolve("remote.git");

        initBareRepository(remote);
        startCluster(attempt -> attempt.withKvBackup(temp.resolve("nodes"), remote.toString(), RestoreMode.AUTO));
        assertEveryNodeReads(RemoteBackup.REMOTE);
    }

    // --- helpers ---
    private void startCluster(Consumer<EmberCluster> backupSection) {
        cluster = EmberTestPorts.startedCluster(PORTS, basePort -> clusterAt(basePort, backupSection), START_BOUND);
    }

    private static EmberCluster clusterAt(int basePort, Consumer<EmberCluster> backupSection) {
        var attempt = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, PREFIX);

        backupSection.accept(attempt);

        return attempt;
    }

    private void assertEveryNodeReads(RemoteBackup expected) {
        var everyNode = Collections.nCopies(CLUSTER_SIZE, expected);
        var report = PollUntil.pollUntil(this::readings, everyNode::equals, SETTING_BUDGET, POLL_INTERVAL);

        assertThat(report.met()).as(() -> report.describe("every node reads " + expected)).isTrue();
    }

    private List<RemoteBackup> readings() {
        return cluster.allNodes()
                      .stream()
                      .map(node -> RemoteBackup.remoteBackup(node.kvStore()))
                      .toList();
    }

    private static void initBareRepository(Path remote) {
        try {
            var process = new ProcessBuilder("git", "init", "--quiet", "--bare", remote.toString()).redirectErrorStream(true)
                                                                                                   .start();
            var output = new String(process.getInputStream().readAllBytes());

            if (process.waitFor() != 0) {
                throw new AssertionError("git init failed: " + output);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new AssertionError(e);
        }
    }
}
