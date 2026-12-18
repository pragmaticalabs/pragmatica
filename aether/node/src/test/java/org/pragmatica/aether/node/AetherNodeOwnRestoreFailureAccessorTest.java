// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4115, ruling C-RHa-2 (a): the accessor hop between the engine's `restoredStateSaveFailure()` and the `Main`
/// watchdog: `AetherNode` over its `RabiaNode`. The `ManageableNode` interface defaults to `Option.none()`, so a
/// missing or wrong override compiles and silently disables the whole arm. Deleted with the re-persist fence in RHc.
///
/// The failure is injected into the REAL engine of an assembled (not started) node by writing its private field,
/// because producing a genuine failed snapshot needs a failing `KVStore.makeSnapshot` that the assembly does not
/// expose. The engine's own recording of the failure is pinned in the consensus module; this test pins only that the
/// hop reads it. The control (empty before the write) shows the accessor is live.
class AetherNodeOwnRestoreFailureAccessorTest {
    private static final Cause SNAPSHOT_FAILED = Causes.cause("KVStore snapshot encode failed: Java heap space");

    @TempDir Path storageRoot;
    private AetherNode node;

    @AfterEach void close() {
        if (node != null) node.stop().await(timeSpan(10).seconds()).unwrap();
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    void restoredStateSaveFailure_isEmpty_onAFreshAssembledNode() {
        node = AetherNode.aetherNode(coreConfig(), () -> {}).unwrap();

        assertThat(node.restoredStateSaveFailure()).isEqualTo(Option.none());
    }

    @Test
    void aetherNode_reportsTheClusterNodesRestoredStateSaveFailure() throws ReflectiveOperationException {
        node = AetherNode.aetherNode(coreConfig(), () -> {}).unwrap();

        failEngineField(rabiaNode(node), "restoredStateSaveFailure");

        assertThat(node.restoredStateSaveFailure()).isEqualTo(Option.some(SNAPSHOT_FAILED));
    }

    /// The watchdog over a real node's accessor: a failed re-persist on the engine reaches the exit once the bound
    /// has passed on an injected clock. Dropping the override leaves the default `Option.none()` and this red.
    @Test
    void watchdog_overARealNode_exits_whenTheRepersistFailureIsSet() throws ReflectiveOperationException {
        node = AetherNode.aetherNode(coreConfig(), () -> {}).unwrap();
        failEngineField(rabiaNode(node), "restoredStateSaveFailure");

        assertThat(exitCauseAfterTheBound()).isEqualTo(SNAPSHOT_FAILED);
    }

    private Object exitCauseAfterTheBound() {
        var now = new AtomicLong(1_000);
        var exits = new CopyOnWriteArrayList<Cause>();
        var watchdog = OwnRestoreWatchdog.ownRestoreWatchdog(node::restoredStateSaveFailure,
                                                             now::get,
                                                             OwnRestoreWatchdog.BOUND,
                                                             exits::add);

        watchdog.tick();
        now.addAndGet(OwnRestoreWatchdog.BOUND.millis());
        watchdog.tick();

        return exits.isEmpty() ? null : exits.getFirst();
    }

    private AetherNodeConfig coreConfig() {
        var self = new NodeId("own-restore-accessor-core");
        return AetherNodeConfig.builder().self(self)
            .coreNodes(List.of(NodeInfo.nodeInfo(self, NodeAddress.nodeAddress("localhost", 6124).unwrap(), Map.of(NodeInfo.LABEL_ROLE, "core"))))
            .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
            .sliceConfig(org.pragmatica.aether.config.SliceConfig.sliceConfig())
            .artifactRepo(org.pragmatica.dht.DHTConfig.FULL).coreMax(1)
            .appHttp(AppHttpConfig.appHttpConfig()).tls(Option.none())
            .quicTls(TlsConfig.selfSignedMutual()).certificateProvider(Option.none())
            .configProvider(Option.none())
            .environment(Option.none()).managementHttpProtocol(org.pragmatica.aether.config.HttpProtocol.H1).storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false)).build();
    }

    private static RabiaNode<?> rabiaNode(AetherNode node) throws ReflectiveOperationException {
        var method = node.getClass().getDeclaredMethod("clusterNode");

        method.setAccessible(true);

        return (RabiaNode<?>) method.invoke(node);
    }

    private static void failEngineField(RabiaNode<?> rabiaNode, String fieldName) throws ReflectiveOperationException {
        var accessor = rabiaNode.getClass().getDeclaredMethod("consensus");

        accessor.setAccessible(true);

        var engine = accessor.invoke(rabiaNode);
        var field = engine.getClass().getDeclaredField(fieldName);

        field.setAccessible(true);
        field.set(engine, Option.some(SNAPSHOT_FAILED));
    }
}
