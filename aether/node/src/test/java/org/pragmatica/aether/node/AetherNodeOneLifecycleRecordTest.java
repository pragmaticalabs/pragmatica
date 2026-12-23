// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4241, ruling (a): a node is ONE lifecycle record. Before the fix `assembleNode` built a record without the management server and
/// returned a SECOND record carrying it, so a stop on the first never stopped the management server and a stop on each ran two stop
/// sequences. The pins: a `stop()` closes the management port, and concurrent `stop()` calls run exactly one stop sequence. The
/// legacy engine's shutdown callback, the one caller of the first record, went with that engine (#2768).
class AetherNodeOneLifecycleRecordTest {
    private static final long JOIN_BOUND_NANOS = 1_000_000_000L;
    private static final String SEQUENCE_START = "Stopping Aether node ";

    @TempDir
    Path tempDir;

    private AetherNode node;
    private int managementPort;
    private LogCapture capture;

    @AfterEach
    void tearDown() {
        Option.option(capture).onPresent(LogCapture::close);
        Option.option(node).onPresent(built -> built.stop()
                                                    .await(timeSpan(60).seconds()));
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_closesTheManagementPort() {
        bootAndStart();
        assertThat(accepts(managementPort)).as("control: the management server listens before the stop").isTrue();
        node.stop().await(timeSpan(60).seconds()).onFailure(cause -> fail("stop must succeed: " + cause.message()));
        assertThat(accepts(managementPort)).as("the stop closes the management port %d",
                                               managementPort)
                  .isFalse();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void concurrentStops_runOneStopSequence() {
        bootAndStart();
        var first = node.stop();
        var concurrent = node.stop();
        var firstResult = first.await(timeSpan(60).seconds());
        var concurrentResult = concurrent.await(timeSpan(60).seconds());
        var startedAt = System.nanoTime();
        var againResult = node.stop().await(timeSpan(60).seconds());
        var againNanos = System.nanoTime() - startedAt;

        assertThat(sequenceStarts()).as("two concurrent stop() calls run exactly one stop sequence")
                  .hasSize(1);
        assertThat(concurrentResult.isSuccess()).as("control: the stop succeeds").isTrue();
        assertThat(firstResult.unwrap()).as("both concurrent stops resolve to the same report").isSameAs(concurrentResult.unwrap());
        assertThat(againResult.unwrap()).as("every stop resolves to the one sequence's report")
                  .isSameAs(concurrentResult.unwrap());
        assertThat(againNanos).as("a stop after completion joins within 1 s, took %d ms", againNanos / 1_000_000L)
                  .isLessThanOrEqualTo(JOIN_BOUND_NANOS);
    }

    private List<String> sequenceStarts() {
        return capture.messages()
                      .stream()
                      .filter(message -> message.startsWith(SEQUENCE_START))
                      .toList();
    }

    private static boolean accepts(int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 500);

            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private void bootAndStart() {
        var self = NodeId.nodeId("one-lifecycle-record-" + UUID.randomUUID()).unwrap();

        managementPort = ClusterTestPorts.freeTcpAndUdpPort();
        node = AetherNode.aetherNode(managementConfig(self, tempDir, managementPort),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        capture = LogCapture.capture(node.getClass(), Level.INFO, true);
        node.start().await(timeSpan(30).seconds()).onFailure(cause -> fail("start must succeed: " + cause.message()));
    }

    private static AetherNodeConfig managementConfig(NodeId self, Path storageRoot, int managementPort) {
        var selfInfo = NodeInfo.nodeInfo(self,
                                         nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                               .self(self)
                               .coreNodes(List.of(selfInfo))
                               .managementPort(managementPort)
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
                               .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                               .build();
    }
}
