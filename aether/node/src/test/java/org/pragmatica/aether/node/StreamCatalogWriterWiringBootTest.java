// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.node.stream.StreamCatalogWriter;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;


/// Pins that a node starts the stream catalog writer (#4470). `StreamCatalogWiringTest` registers the routes itself, so a node that never
/// registers them would leave it green.
///
/// A real single-node boot. The writer raises its alarms before it submits anything, so they show that it runs without a committed leader: a
/// stream configuration without an incarnation is committed, and a `LeaderChange` naming this node is routed on the node's own bus. The control
/// shows no alarm before that.
class StreamCatalogWriterWiringBootTest {
    /// #1276: node storage lives here, never under the machine-global `/data/aether/...` default.
    @TempDir
    Path tempDir;

    private static final String STREAM = "shop:orders:1.0.0";
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration STEP_BOUND = Duration.ofSeconds(20);
    private static final String ALARM = OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED.code();

    private AetherNode node;
    private LogCapture logs;

    @BeforeEach
    void setUp() {
        logs = LogCapture.capture(StreamCatalogWriter.class.getName(), Level.WARN, false);
    }

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        }

        logs.close();
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void aGainedLeadership_startsTheStreamCatalogWriter_throughTheNodesRouter() {
        node = AetherNode.aetherNode(minimalConfig(tempDir),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(START_BOUND).onFailure(cause -> fail("start() must succeed: " + cause.message()));
        commitWithoutIncarnation();
        assertThat(alarms()).as("control: no alarm before the leadership is routed").isEmpty();
        node.route(LeaderNotification.leaderChange(Option.some(node.self()),
                                                   true));
        await().atMost(STEP_BOUND)
             .untilAsserted(() -> assertThat(alarms()).as("the node's catalog writer names the refused stream")
                                            .isNotEmpty());
    }

    private List<String> alarms() {
        return logs.messages()
                   .stream()
                   .filter(line -> line.contains(ALARM) && line.contains(STREAM))
                   .toList();
    }

    private void commitWithoutIncarnation() {
        var kvStore = node.kvStore();
        var key = StreamConfigKey.streamConfigKey(STREAM);
        var value = StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(STREAM), 77L);

        kvStore.process(kvStore.createBatch(List.of(new KVCommand.Put<>(key, value))));
        assertThat(kvStore.get(key)).as("precondition: the configuration commits").isEqualTo(Option.some(value));
    }

    /// The #858 single-node boot fixture: `self` in `coreNodes`, mutual self-signed QUIC TLS, management
    /// and app HTTP off.
    private static AetherNodeConfig minimalConfig(Path storageRoot) {
        var self = NodeId.nodeId("stream-catalog-writer-boot-" + UUID.randomUUID()).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self,
                                         nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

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
                               .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                               .build();
    }
}
