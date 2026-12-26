// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.TlsConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4775 — which voter changes halt a node built by [AetherNode]: one whose listener throws does, on a worker as on a core;
/// one that lands late in a graceful stop does not, so the stop completes and the process keeps its normal exit status.
/// The halt is recorded instead of taken; everything else is the node's own wiring. The node is built, not started.
class AetherNodeVoterChangeHaltTest {
    private static final NodeId SELF = new NodeId("h4775-self");
    private static final NodeId CORE = new NodeId("h4775-core");
    private static final long NEXT_EPOCH = 7;

    @TempDir
    Path tempDir;

    private final List<Integer> halts = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch reached = new CountDownLatch(1);
    private AetherNode node;

    @AfterEach
    void tearDown() {
        release.countDown();
        node.stop().await(timeSpan(40).seconds());
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 90, unit = SECONDS)
    void throwingVoterListener_onAWorker_haltsTheNodeWithCode70() throws Exception {
        boot(true);
        cluster().onVoterConfiguration(AetherNodeVoterChangeHaltTest::throwAtNextEpoch);
        assertThat(halts).as("control: nothing halts before the voter change").isEmpty();

        Result.lift(() -> cluster().installPassiveVoters(voters(NEXT_EPOCH)));

        assertThat(halts).containsExactly(AetherNode.EXIT_KV_DISPATCHER_FAILED);
    }

    /// The change reaches the replica-set controller after the stop closed it.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void voterChangeLateInAGracefulStop_onAWorker_doesNotHalt_andTheStopCompletes() throws Exception {
        boot(true);
        stopUpToTheClusterNode();

        Result.lift(() -> cluster().installPassiveVoters(voters(NEXT_EPOCH)));

        assertInstalledWithoutHalt(NEXT_EPOCH);
    }

    @Test
    @Timeout(value = 90, unit = SECONDS)
    void voterChangeLateInAGracefulStop_onACore_doesNotHalt_andTheStopCompletes() throws Exception {
        boot(false);
        stopUpToTheClusterNode();

        Result.lift(() -> cluster().initializeVoters(voters(1)));

        assertInstalledWithoutHalt(1);
    }

    private void assertInstalledWithoutHalt(long epoch) throws Exception {
        assertThat(halts).as("a voter change during a graceful stop must not halt the node").isEmpty();
        assertThat(cluster().voterConfiguration().map(VoterConfiguration::epoch).or(-1L)).as("the change was installed").isEqualTo(epoch);
        release.countDown();
        assertThat(node.stop().await(timeSpan(40).seconds()).isSuccess()).as("the graceful stop completes").isTrue();
        assertThat(halts).as("nothing halted by the end of the stop").isEmpty();
    }

    private void stopUpToTheClusterNode() throws InterruptedException {
        node.holdStop(AetherNode.StopStage.CLUSTER_NODE, new CountDownLatch(1) {
            @Override
            public void await() throws InterruptedException {
                reached.countDown();
                release.await();
            }
        });
        Thread.ofVirtual().start(() -> node.stop());
        assertThat(reached.await(60, SECONDS)).as("the stop reached the cluster node step").isTrue();
        assertThat(halts).as("control: nothing halted before the voter change").isEmpty();
    }

    private static void throwAtNextEpoch(VoterConfiguration configuration) {
        if (configuration.epoch() == NEXT_EPOCH) {
            throw new IllegalStateException("h4775");
        }
    }

    private static VoterConfiguration voters(long epoch) {
        return VoterConfiguration.voterConfiguration(epoch, List.of(CORE, SELF)).unwrap();
    }

    private RabiaNode<?> cluster() throws Exception {
        var accessor = node.getClass().getDeclaredMethod("clusterNode");

        accessor.setAccessible(true);

        return (RabiaNode<?>) accessor.invoke(node);
    }

    private void boot(boolean worker) {
        var self = NodeInfo.nodeInfo(SELF,
                                     nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap(),
                                     worker ? Map.of(NodeInfo.LABEL_ROLE, "worker") : Map.of());
        var core = NodeInfo.nodeInfo(CORE, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());
        var config = AetherNodeConfig.builder()
                                     .self(SELF)
                                     .coreNodes(worker ? List.of(self, core) : List.of(self))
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
                                     .build();

        node = AetherNode.aetherNode(config, AetherNode.haltingDispatcherSink(halts::add))
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
    }
}
