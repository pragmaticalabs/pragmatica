// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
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
import org.pragmatica.storage.MountClaim;
import org.pragmatica.testlogging.LogCapture;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4748, through the REAL boot path: a node that stops keeps the directory of a block storage while a delete in it is running. The
/// delete is held for the whole stop, so only the wait's bound can end the wait: the report then names the storage, and the directory
/// stays claimed until the delete ends. The hold is the log line a delete ends with, which is written inside the operation.
class StorageDeleteStopBootTest {
    private static final long DISK_MAX_BYTES = 256L * 1024 * 1024;
    private static final TimeSpan BOUND = timeSpan(30).seconds();
    private static final String SELF = "storage-delete-stop-boot-test";
    private static final String TIER_LOGGER = "org.pragmatica.storage.LocalDiskTier";

    @TempDir
    Path tempDir;

    private final CountDownLatch deleting = new CountDownLatch(1);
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
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileADeleteIsRunning_keepsTheDirectoryUntilItEnds_andNamesTheStorage() throws InterruptedException {
        node = AetherNode.aetherNode(minimalConfig(), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(BOUND).onFailure(cause -> fail("start must succeed: " + cause.message()));

        var directory = tempDir.resolve("artifacts");
        var storage = node.storageSetups().get("artifacts").instance();
        var block = storage.put("held".getBytes(StandardCharsets.UTF_8))
                           .await(BOUND)
                           .onFailure(cause -> fail("fixture: the block must be stored: " + cause.message()))
                           .unwrap();

        try (var _ = LogCapture.capture(TIER_LOGGER, Level.DEBUG, true, this::holdTheDelete)) {
            var deleter = Thread.ofPlatform().start(() -> storage.delete(block));

            assertThat(deleting.await(BOUND.millis(), MILLISECONDS)).as("fixture: the delete is held").isTrue();

            var report = node.stop().await(BOUND).onFailure(cause -> fail("stop must resolve: " + cause.message())).unwrap();

            MountClaim.claim(directory, "another-node")
                      .onSuccess(_ -> fail("the stop gave the directory up while a delete in it was running"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(MountClaim.Held.class));
            assertThat(report.failures()).as("the stop waited for the held delete to its bound and reports it, once")
                                         .singleElement()
                                         .satisfies(failure -> assertThat(failure.cause().message()).contains("directory of storage 'artifacts'"));
            release.countDown();
            // A claim of the same node waits for the release.
            MountClaim.claim(directory, SELF, BOUND)
                      .onFailure(cause -> fail("the end of the delete must give the directory up: " + cause.message()))
                      .onSuccess(MountClaim::release);
            deleter.join();
        }
    }

    private void holdTheDelete(LogEvent event) {
        var message = event.getMessage().getFormattedMessage();

        if (message.startsWith("Deleted block file") && message.contains(tempDir.resolve("artifacts").toString())) {
            deleting.countDown();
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
        var self = NodeId.nodeId(SELF).unwrap();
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
