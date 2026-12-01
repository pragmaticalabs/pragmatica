// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.TestInstance;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.FloorNotHeld;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.config.ConfigService;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3413 P11a: the slice rows the drain floor reads are wired in production order, on a booted node. Two holders feed two rosters:
///  - the topology assembly's roster reads its rows through the `sliceRowsRef` that `AetherNode` sets once the deployment wiring exists
///    (`CoreRetirementCallSiteTest` pins that the roster reads the holder; this pins that the node sets it, to the node's own source);
///  - the quorum-loss unit's roster, which backs the operator's drain port, is handed `deploymentWiring.sliceRows()` at assembly: an
///    operator drain of the only ACTIVE host of a slice must be refused for the floor, not admitted because the roster saw no rows.
/// The refusal is read after an admitted control drain on the same node, so it is the floor's and not a missing authority's.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DrainSliceRowsWiringBootTest {
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration AUTHORITY_BOUND = Duration.ofSeconds(30);
    private static final long LEADER_SEQUENCE = 1_000_000L;
    private static final NodeId FREE = NodeId.nodeId("slice-rows-free-worker").unwrap();
    private static final NodeId SOLE_HOST = NodeId.nodeId("slice-rows-sole-host-worker").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.example:slice-rows-wiring:1.0.0").unwrap();

    private AetherNode node;
    private NodeId self;
    private AssemblyObserver.QuorumLoss quorumLoss;
    private AtomicReference<SliceRowSource> sliceRowsRef;

    @BeforeAll
    void boot() throws IOException {
        var tempDir = Files.createTempDirectory("drain-slice-rows");
        self = NodeId.nodeId("drain-slice-rows-boot-" + UUID.randomUUID()).unwrap();

        try (var capture = AssemblyObserver.capture()) {
            node = AetherNode.aetherNode(minimalConfig(self, tempDir, ClusterTestPorts.freeTcpAndUdpPort()), () -> {})
                             .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                             .unwrap();
            quorumLoss = capture.quorumLoss();
            sliceRowsRef = capture.sliceRows();
        }
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));
        admitWorker(FREE);
        admitWorker(SOLE_HOST);
        commitLeaderKey(self);
        writeActiveRow(SOLE_HOST);
    }

    @AfterAll
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void topologyRostersSliceRowsHolder_isSetToTheNodesOwnSource() {
        assertThat(sliceRowsRef).as("the topology assembly's holder was observed").isNotNull();
        assertThat(sliceRowsRef.get()).as("AetherNode set the holder once the deployment wiring existed").isNotNull();

        var seen = new ArrayList<NodeId>();

        sliceRowsRef.get().forEachRow(node.kvStore(), (host, artifact, state) -> seen.add(host));

        assertThat(seen).as("the holder's source reads this node's own KV-Store rows").contains(SOLE_HOST);
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void operatorDrain_ofTheOnlyActiveHostOfASlice_isRefusedForTheFloor_afterAnAdmittedControl() {
        var port = quorumLoss.drain().drainPort();

        await().atMost(AUTHORITY_BOUND)
               .until(() -> port.request(FREE).await(START_BOUND).isSuccess());

        var refused = port.request(SOLE_HOST).await(START_BOUND);

        assertThat(refused.isFailure()).as("the drain of the only ACTIVE host is not admitted").isTrue();
        refused.onSuccess(_ -> fail("must be refused"))
               .onFailure(cause -> assertThat(cause).as("refused for the slice floor, with the rows the node holds").isInstanceOf(FloorNotHeld.class));
    }

    private void admitWorker(NodeId worker) {
        var fsm = quorumLoss.inputs().membershipFsm();

        fsm.onMemberDescriptor(NodeInfo.nodeInfo(worker, new NodeAddress(worker.id(), 6000), Map.of(NodeInfo.LABEL_ROLE, "worker")));
        fsm.onSwimHealthy(worker, 1L);
        quorumLoss.inputs().swimHealthDetector().bootTokens().onPresent(tokens -> tokens.admit(worker, 1L));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void writeActiveRow(NodeId host) {
        var kvStore = node.kvStore();

        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(SliceObservedKey.sliceObservedKey(host, SLICE),
                                                                               new SliceObservedValue(SliceObservedState.ACTIVE,
                                                                                                      1L,
                                                                                                      new Generation(1L, 1L),
                                                                                                      new ProcessIncarnation(1L, 0L),
                                                                                                      Option.none(),
                                                                                                      false,
                                                                                                      1,
                                                                                                      List.of(),
                                                                                                      0L)))));
        KvDelivery.awaitDelivered(kvStore);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeaderKey(NodeId leader) {
        var kvStore = node.kvStore();

        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               LeaderValue.leaderValue(leader, LEADER_SEQUENCE)))));
        KvDelivery.awaitDelivered(kvStore);
    }

    private static AetherNodeConfig minimalConfig(NodeId self, Path storageRoot, int managementPort) {
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                               .self(self)
                               .coreNodes(List.of(selfInfo))
                               .managementPort(managementPort)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.FULL)
                               .coreMax(1)
                               .appHttp(AppHttpConfig.appHttpConfig(false,
                                                                    AppHttpConfig.DEFAULT_APP_HTTP_PORT,
                                                                    Map.of(),
                                                                    AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                                                    SecurityMode.NONE,
                                                                    Option.empty(),
                                                                    HttpProtocol.H1)
                                                     .unwrap())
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
