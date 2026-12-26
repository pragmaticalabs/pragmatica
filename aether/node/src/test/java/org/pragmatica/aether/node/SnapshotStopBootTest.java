// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testlogging.LogCapture;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4735, through the REAL boot path: `stop()` waits for a metadata snapshot that is being written. The write is held for the
/// whole stop, so only the wait's bound can end it, and the report then names the storage: a stop that does not wait reports
/// nothing. The hold is the log line a snapshot ends with, which is written inside the write (before its lock is released).
class SnapshotStopBootTest {
    private static final long DISK_MAX_BYTES = 256L * 1024 * 1024;
    private static final TimeSpan BOUND = timeSpan(30).seconds();
    private static final String SNAPSHOT_LOGGER = "org.pragmatica.storage.DefaultSnapshotManager";
    private static final String WRITER = "held-snapshot-writer";

    @TempDir
    Path tempDir;

    private final CountDownLatch writing = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private AetherNode node;

    @AfterEach
    void tearDown() {
        release.countDown();
        Option.option(node).onPresent(booted -> booted.stop().await(BOUND));
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 90, unit = SECONDS)
    void stop_whileASnapshotIsBeingWritten_waitsForItUpToTheBound_andNamesTheStorage() throws InterruptedException {
        node = AetherNode.aetherNode(minimalConfig(), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(BOUND).onFailure(cause -> fail("start must succeed: " + cause.message()));

        try (var _ = LogCapture.capture(SNAPSHOT_LOGGER, Level.INFO, true, this::holdTheWriter)) {
            var writer = Thread.ofPlatform().name(WRITER).start(node.storageSetups().get("artifacts").snapshotManager()::forceSnapshot);

            assertThat(writing.await(BOUND.millis(), MILLISECONDS)).as("fixture: the snapshot write is held").isTrue();

            var report = node.stop().await(BOUND).onFailure(cause -> fail("stop must resolve: " + cause.message())).unwrap();

            assertThat(report.failures()).as("the stop waited for the held write to its bound and reports it, once")
                                         .singleElement()
                                         .satisfies(failure -> assertThat(failure.cause().message()).contains("snapshot of storage 'artifacts'"));
            release.countDown();
            writer.join();
        }
    }

    private void holdTheWriter(LogEvent event) {
        if (WRITER.equals(event.getThreadName()) && event.getMessage().getFormattedMessage().startsWith("Snapshot taken")) {
            writing.countDown();
            awaitRelease();
        }
    }

    private void awaitRelease() {
        try {
            release.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private AetherNodeConfig minimalConfig() {
        var self = NodeId.nodeId("snapshot-stop-boot-test").unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());
        // Everything on disk lands under tempDir: `content` and the stream data dir derive from this path.
        var artifactsConfig = new StorageConfig(8L * 1024 * 1024,
                                                DISK_MAX_BYTES,
                                                tempDir.resolve("artifacts").toString(),
                                                tempDir.resolve("snapshots").toString(),
                                                1000,
                                                "60s",
                                                5,
                                                "",
                                                false);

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
                                .configProvider(Option.none())
                                .environment(Option.none())
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(Map.of("artifacts", artifactsConfig))
                                .build();
    }
}
