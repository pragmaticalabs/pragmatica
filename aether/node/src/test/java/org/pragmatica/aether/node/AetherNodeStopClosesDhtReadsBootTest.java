// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTError;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4457: a plain node stop closes the node's DHT store to reads before its peers can see it leave. The stop is held at its deployment wiring
/// step ([AetherNode#holdStop]), which comes before SWIM is stopped and before the network closes, so at that point no peer has a reason to drop
/// the node from its ring. What the node would answer there is what a request it is still working on gets.
class AetherNodeStopClosesDhtReadsBootTest {
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final TimeSpan STOP_BOUND = timeSpan(AetherNode.STOP_BUDGET.millis() + 10_000L).millis();
    private static final TimeSpan ANSWER_BOUND = timeSpan(10).seconds();
    private static final NodeId PEER = new NodeId("reading-peer");
    private static final byte[] KEY = "stop-closes-reads/key".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALUE = "value".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tempDir;

    private final CountDownLatch held = new CountDownLatch(1);
    private AetherNode node;

    @BeforeEach
    void bootWithAStoredValue() {
        node = AetherNode.aetherNode(config(), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(START_BOUND).onFailure(cause -> fail("start must succeed: " + cause.message()));
        dht().putLocal(KEY, VALUE).await(ANSWER_BOUND).onFailure(cause -> fail("setup: stored: " + cause.message()));
        node.holdStop(AetherNode.StopStage.DEPLOYMENT_WIRING, held);
    }

    @AfterEach
    void tearDown() {
        held.countDown();
        Option.option(node).onPresent(started -> started.stop().await(STOP_BOUND));
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void aPeersRead_isRefusedAsCatchingUp_beforeTheStoppingNodeLeaves() {
        assertThat(answerToPeer().value().isPresent()).as("control: a running node answers with the value").isTrue();

        var stopping = node.stop();
        var answer = answerToPeer();

        assertThat(stopping.isResolved()).as("instrument: the stop is held before SWIM and the network stop").isFalse();
        assertThat(answer.readiness()).isEqualTo(DHTMessage.Readiness.CATCHING_UP);
        assertThat(answer.value().isPresent()).as("a value would vote whatever the readiness").isFalse();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void itsOwnRead_isRefusedAsClosed_beforeTheStoppingNodeLeaves() {
        assertThat(dht().getLocal(KEY).await(ANSWER_BOUND).isSuccess()).as("control: a running node reads its own store").isTrue();

        var stopping = node.stop();
        var outcome = dht().getLocal(KEY).await(ANSWER_BOUND);

        assertThat(stopping.isResolved()).as("instrument: the stop is held before SWIM and the network stop").isFalse();
        assertThat(outcome.isFailure()).as("a stopping node's own read: %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.StorageClosedToReads.class));
    }

    private DHTMessage.GetResponse answerToPeer() {
        var answer = Promise.<DHTMessage.GetResponse>promise();

        dht().handleGetRequest(new DHTMessage.GetRequest("stop-read", PEER, KEY), answer::succeed);

        return answer.await(ANSWER_BOUND).onFailure(cause -> fail("the node must answer: " + cause.message())).unwrap();
    }

    private DHTNode dht() {
        return node.dhtNode().unwrap();
    }

    private AetherNodeConfig config() {
        var self = NodeId.nodeId("stop-closes-reads-boot-test").unwrap();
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
                                .build();
    }
}
