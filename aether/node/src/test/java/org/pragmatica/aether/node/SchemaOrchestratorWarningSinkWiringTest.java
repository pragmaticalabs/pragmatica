// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StreamingConfig;
import org.pragmatica.aether.controller.ControllerConfig;
import org.pragmatica.aether.deployment.schema.SchemaOrchestratorService;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.pragmatica.lang.Result.lift;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.utils.Causes.cause;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;


/// FDB-2a (#2591, #2660): the node hands the schema orchestrator the event aggregator's operator-warning sink. The
/// orchestrator raises the fence warnings and their recoveries through that sink; unbound, it writes a log line only and the
/// operator's event log never sees them. Pinned by behaviour on a booted node: the booted node's own orchestrator raises
/// `schema-migration-fence-held`, and the node's own event aggregator must have it.
///
/// Raising that warning for real needs a database session that holds the migration fence, and an elected leader, neither of
/// which this boot has. The test therefore enters the orchestrator at its raising step (`warnIfLongHeld`, private, by
/// reflection). Not pinned here: the path from a fenced database to that step.
class SchemaOrchestratorWarningSinkWiringTest {
    private static final String HELD_CODE = "schema-migration-fence-held";
    private static final String DATASOURCE = "database.wiring";
    private static final Duration DELIVERY_BOUND = Duration.ofSeconds(30);

    @TempDir
    Path tempDir;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> fail("stop() must succeed: " + cause.message()));
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void bootedNodesSchemaOrchestrator_raisingFenceHeld_reachesTheNodesOperatorWarningSink() {
        node = AetherNode.aetherNode(config(),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        raiseFenceHeld(node.schemaOrchestrator());
        // The node's sink hands the warning to its own thread, so delivery is awaited.
        await().atMost(DELIVERY_BOUND).untilAsserted(() -> assertHeldRaised(node.eventAggregator()));
    }

    private static void assertHeldRaised(ClusterEventAggregator aggregator) {
        assertThat(RaisedWarnings.raised(aggregator, HELD_CODE, DATASOURCE)).as("the orchestrator's sink is the node's operator-warning sink; raised codes: %s",
                                                                                RaisedWarnings.codesRaised(aggregator))
                  .isTrue();
    }

    private static void raiseFenceHeld(SchemaOrchestratorService orchestrator) {
        lift(() -> warnIfLongHeld(orchestrator).invoke(orchestrator,
                                                       DATASOURCE,
                                                       cause("another session holds the migration fence"),
                                                       SchemaOrchestratorService.HELD_WARNING_THRESHOLD)).onFailure(failure -> fail("raising must succeed: " + failure.message()));
    }

    private static Method warnIfLongHeld(SchemaOrchestratorService orchestrator) throws ReflectiveOperationException {
        var method = orchestrator.getClass().getDeclaredMethod("warnIfLongHeld", String.class, Cause.class, int.class);

        method.setAccessible(true);

        return method;
    }

    private AetherNodeConfig config() {
        var self = NodeId.nodeId("schema-warning-sink-boot-" + UUID.randomUUID()).unwrap();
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
                               .storageConfig(HermeticStorage.nodeStorageIn(tempDir, false))
                               .backupConfig(Option.none())
                               .membership(Option.none())
                               .streaming(StreamingConfig.streamingConfig())
                               .protocol(ProtocolConfig.defaultConfig())
                               .sliceAction(SliceActionConfig.sliceActionConfig())
                               .cache(DHTConfig.CACHE_DEFAULT)
                               .controllerConfig(ControllerConfig.DEFAULT)
                               .autoHeal(AutoHealConfig.DEFAULT)
                               .build();
    }
}
