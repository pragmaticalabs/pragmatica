// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testing.PollUntil;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3413 P14c (v3898 F1): the E5 seams are wired in the production node. The node is assembled through the production assembly and the
/// manager is read off the booted node, never built by hand: the three seams (ledger reader, ledger submit, process liveness) are what
/// the assembly set, so a seam it forgot to set reads here as the refusal or the failure of an unset one.
///  - an attest of a node with no entry is refused as NOT HELD: an unset reader or an unset liveness would refuse it as SEAM UNWIRED
///    ([ClusterTopologyManager.DrainAttestRefusal.SeamUnwired]), the false answer v3898 F2 closed;
///  - an attest of a node whose entry the node's own ledger holds commits `Attested` through the node's own ledger writer and the ledger
///    ends that entry as ATTESTED: an unset submit would fail with its own cause, and nothing would end.
/// A lone node never elects itself, so (as in LeaderKeyCommitWiringBootTest) the fixture commits the `LeaderKey` naming it and activates the
/// manager the way a leader-gain edge does.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AetherNodeDrainE5SeamsBootTest {
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration AUTHORITY_BOUND = Duration.ofSeconds(30);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(100);
    private static final long LEADER_SEQUENCE = 1_000_000L;
    private static final long ENTRY_TOKEN = 7L;
    private static final String OPERATOR = "alice";

    private AetherNode node;
    private NodeId self;
    private ClusterTopologyManager manager;

    @BeforeAll
    void boot() throws Exception {
        var tempDir = Files.createTempDirectory("drain-e5-seams");

        self = NodeId.nodeId("drain-e5-seams-boot-" + UUID.randomUUID()).unwrap();
        node = AetherNode.aetherNode(minimalConfig(self, tempDir), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));
        manager = node.clusterTopologyManager()
                      .fold(() -> fail("the node must expose its topology manager"),
                            held -> held);
        commitLeaderKey();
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
    void attestOfANodeWithNoEntry_isRefusedNotHeld_neverSeamUnwired() {
        var unheld = NodeId.nodeId("drain-e5-unheld-" + UUID.randomUUID()).unwrap();

        var cause = failureOf(attestedWhenTheLeaderIsReady(unheld));

        assertThat(cause).as("the reader and the liveness are wired, so the answer is a domain fact about the ledger").isInstanceOf(DrainAttestRefusal.NotHeld.class);
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void attestOfANodeWithAnEntry_commitsThroughTheNodesLedgerWriter_andTheLedgerEndsItAttested() {
        var target = NodeId.nodeId("drain-e5-held-" + UUID.randomUUID()).unwrap();

        seedEntry(target);

        var outcome = attestedWhenTheLeaderIsReady(target);

        assertThat(outcome.isSuccess()).as("attest through the wired seams: %s", outcome).isTrue();
        var ledger = node.kvStore()
                         .getTyped(DrainLedgerKey.INSTANCE, AetherValue.DrainLedger.class)
                         .fold(() -> fail("the ledger must be committed"), held -> held);

        assertThat(ledger.queue()).as("the entry is gone from the open queue").extracting(OpenDrain::target).doesNotContain(target);
        assertThat(ledger.ends()).as("the ledger ended it as attested").anySatisfy(end -> {
            assertThat(end.target()).isEqualTo(target);
            assertThat(end.cause()).isEqualTo(EndCause.ATTESTED);
        });
    }

    /// A lone node never fires the leader-gain edge that activates its manager, so the fixture plays it: each poll activates the manager (idempotent while its
    /// tenure is current, and again should a leader-change event have ended it) and attests. Until the tenure is published the manager refuses NOT_ACTIVE,
    /// and until the node's committed core authority is reached the ledger writer refuses NOT_ACTIVE and changes nothing; either answer is asked again,
    /// any other answer is final.
    private Result<Unit> attestedWhenTheLeaderIsReady(NodeId target) {
        return PollUntil.pollUntil(() -> activatedAttest(target),
                                   outcome -> outcome.isSuccess() || !isNotActive(outcome),
                                   AUTHORITY_BOUND,
                                   POLL_INTERVAL)
                        .finalValue();
    }

    private Result<Unit> activatedAttest(NodeId target) {
        manager.activate();

        return manager.attestDrain(target, OPERATOR).await(START_BOUND);
    }

    private static boolean isNotActive(Result<Unit> outcome) {
        var cause = failureOf(outcome);

        return cause instanceof DrainAttestRefusal.NotActive || cause instanceof DrainLedgerWriter.Failure.NotActive;
    }

    private static Cause failureOf(Result<Unit> outcome) {
        var held = new AtomicReference<Cause>();

        outcome.onFailure(held::set);

        return Option.option(held.get())
                     .fold(() -> fail("the attest must fail here, it answered " + outcome), cause -> cause);
    }

    /// The ledger holds an UNSTARTED open entry of `target`, a node the membership has never seen: no liveness shows its process live, so the
    /// operator's statement is not refused and reaches the submit.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void seedEntry(NodeId target) {
        var kvStore = node.kvStore();
        var entry = OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), ENTRY_TOKEN, Origin.OPERATOR, false, Option.none(), 0L);
        var mutation = new KVCommand.Mutation(DrainLedgerKey.INSTANCE,
                                              kvStore.getTyped(DrainLedgerKey.INSTANCE, AetherValue.DrainLedger.class).map(Object.class::cast),
                                              Option.option(AetherValue.DrainLedger.drainLedger(List.of(entry), List.of())));
        var transaction = new KVCommand.LeaderTransaction(DrainLedgerKey.INSTANCE,
                                                          "e5-seams-boot",
                                                          LeaderValue.leaderValue(self, LEADER_SEQUENCE),
                                                          List.of(),
                                                          List.of(mutation));

        kvStore.process(kvStore.createBatch((List) List.of(transaction)));
        KvDelivery.awaitDelivered(kvStore);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeaderKey() {
        var kvStore = node.kvStore();

        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               LeaderValue.leaderValue(self, LEADER_SEQUENCE)))));
        KvDelivery.awaitDelivered(kvStore);
    }

    private static AetherNodeConfig minimalConfig(NodeId self, Path storageRoot) {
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
