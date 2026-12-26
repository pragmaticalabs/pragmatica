// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.testlogging.LogCapture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;


/// A real booted node applies its own departed record: it exits through the hook production binds to
/// `halt(EXIT_IDENTITY_REFUSED)`, and not when its own `DrainProcedure` already runs. Pins what `AetherNode` hands the deployment
/// wiring (the exit and the drain read); the edge itself is `OwnDepartedHaltTest`'s. The exits are counted, so no JVM halts.
class OwnDepartedHaltBootTest {
    @TempDir
    Path tempDir;

    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration BOUND = Duration.ofSeconds(20);
    private static final Duration QUIET = Duration.ofSeconds(3);
    /// Above any epoch the booted node commits for itself.
    private static final long LATEST_EPOCH = 1_000_000L;

    private final AtomicInteger drainExits = new AtomicInteger();
    private final AtomicInteger identityExits = new AtomicInteger();
    private MessageRouter.DelegateRouter delegateRouter;
    private AetherNode node;
    private long bootToken;
    private BootTokens tokens;
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture("org.pragmatica.aether", Level.INFO, false);
    }

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        capture.close();
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 180, unit = SECONDS)
    void ownDepartedRecord_exitsThroughTheIdentityRefusedExit() {
        boot();
        assertThat(identityExits.get()).as("control: a healthy node does not exit").isZero();

        plantDepartedRecord();

        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(identityExits.get()).isEqualTo(1));
        assertThat(count("removed by the majority; start it under a fresh NodeId")).isEqualTo(1);
        assertThat(drainExits.get()).as("not the drain's exit").isZero();
    }

    @Test
    @Timeout(value = 180, unit = SECONDS)
    void ownDepartedRecord_whileTheDrainRuns_leavesTheExitToTheDrain() {
        boot();
        commit(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(node.self(), 1)));
        delegateRouter.route(DrainPings.commandingHead(node.self(), node.self(), bootToken));
        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(count("DrainProcedure: DRAINING")).isEqualTo(1));

        plantDepartedRecord();

        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(count("applied its own departed record while draining"))
                   .as("control: the departed record was applied and the drain was seen").isEqualTo(1));
        await().during(QUIET)
               .atMost(BOUND)
               .untilAsserted(() -> assertThat(identityExits.get()).isZero());
        assertThat(count("removed by the majority")).isZero();
    }

    /// #4757: a peer's refusal reaches the same exit hook when no drain runs.
    @Test
    @Timeout(value = 180, unit = SECONDS)
    void refusedByThePeers_exitsThroughTheIdentityRefusedExit() {
        boot();
        assertThat(identityExits.get()).as("control: a healthy node does not exit").isZero();

        tokens.selfRefused("was removed from the cluster");

        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(identityExits.get()).isEqualTo(1));
        assertThat(drainExits.get()).as("not the drain's exit").isZero();
    }

    /// #4757: the refusal must not cut a drain short. Pins that `AetherNode` hands its own drain's state to the SWIM assembly.
    @Test
    @Timeout(value = 180, unit = SECONDS)
    void refusedByThePeers_whileTheDrainRuns_leavesTheExitToTheDrain() {
        boot();
        commit(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(node.self(), 1)));
        delegateRouter.route(DrainPings.commandingHead(node.self(), node.self(), bootToken));
        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(count("DrainProcedure: DRAINING")).isEqualTo(1));

        tokens.selfRefused("was removed from the cluster");

        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(count("was refused by the cluster while draining"))
                   .as("control: the refusal arrived and the drain was seen").isEqualTo(1));
        await().during(QUIET)
               .atMost(BOUND)
               .untilAsserted(() -> assertThat(identityExits.get()).isZero());
    }

    private void boot() {
        delegateRouter = MessageRouter.DelegateRouter.delegate();
        try (var assembly = AssemblyObserver.capture()) {
            node = AetherNode.aetherNode(minimalConfig(tempDir),
                                          delegateRouter,
                                          NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                          drainExits::incrementAndGet,
                                          identityExits::incrementAndGet,
                                          () -> {})
                             .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                             .unwrap();
            bootToken = DrainPings.bootTokenOf(assembly);
            tokens = assembly.quorumLoss()
                             .inputs()
                             .swimHealthDetector()
                             .bootTokens()
                             .onEmpty(() -> fail("instrument: the booted node has a token registry"))
                             .unwrap();
        }
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void commit(KVCommand command) {
        var store = node.kvStore();

        store.process(store.createBatch(List.of(command)));
        KvDelivery.awaitDelivered(store);
    }

    /// Plants until the store holds the record: the store skips an entry whose slot is below its revision and still answers success, and the
    /// booted node's own engine may move the revision between the read and the apply.
    private void plantDepartedRecord() {
        await().atMost(BOUND)
               .untilAsserted(this::assertPlanted);
        KvDelivery.awaitDelivered(node.kvStore());
    }

    private void assertPlanted() {
        applyDepartedRecord();
        assertThat(ownCommittedPhase()).as("the store holds this node's departed record")
                                       .isEqualTo(Option.some(NodePhase.DEPARTED));
    }

    /// This node's departed record as the leader's effect reaches the store: the key is leader-authorized, so a plain put of it is refused.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void applyDepartedRecord() {
        var raw = (KVStore) node.kvStore();
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE,
                                          revision,
                                          revision,
                                          "plant",
                                          List.of(new KVCommand.Put(NodeRecordKey.nodeRecordKey(node.self()), departedRecord()))));
    }

    private Option<NodePhase> ownCommittedPhase() {
        return node.kvStore()
                   .getTyped(NodeRecordKey.nodeRecordKey(node.self()), NodeRecordValue.class)
                   .map(NodeRecordValue::phase);
    }

    private NodeRecordValue departedRecord() {
        return NodeRecordValue.nodeRecordValue(LATEST_EPOCH,
                                               NodePhase.DEPARTED,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(bootToken)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    private long count(String fragment) {
        return capture.messages()
                       .stream()
                       .filter(line -> line.contains(fragment))
                       .count();
    }

    /// The #858 single-node boot fixture: `self` in `coreNodes`, mutual self-signed QUIC TLS, management
    /// and app HTTP off.
    private static AetherNodeConfig minimalConfig(Path storageRoot) {
        var self = NodeId.nodeId("own-departed-halt-boot-" + UUID.randomUUID()).unwrap();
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
                                .configProvider(Option.none())
                                .environment(Option.none())
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                                .build();
    }
}
