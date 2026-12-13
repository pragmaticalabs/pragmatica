// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.cluster.metrics.DirectoryVersion;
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

/// #3980 D1 (C-P12B-HOLD), site 3 of 3: the ASSEMBLY wiring. A real node receives the leader's ping while the ledger view is
/// [head d OPEN, this node QUEUED] and the ping's `drainNodes` names this node. The chain is production's own:
///
/// ```text
///   ClusterSyncPing(drainNodes=[self], drainView=[d OPEN, self QUEUED])   injected at the router
///     -> ClusterSyncCollector.onClusterSyncPing -> handleDrainCommand
///     -> DrainAssembly.commandedDrain (metrics drain-command handler, DrainAssembly:285) -> DrainProcedure.initiate(COMMANDED)
/// ```
///
/// Nothing on the chain consults the view head; `commandedDrain` is handed no view at all.
///
/// Invariant (#3980 D1): at most one commanded drain is delivered; only the ledger view head is ever commanded, a QUEUED entry never is.
/// Failure input: ledger [head d OPEN, q QUEUED] with q = this node: q must not start a `DrainProcedure`.
///
/// Control for the real assertion: the ping WAS processed (`commandedDrainNodes()` holds self, written before the drain check), and the
/// same ping with this node as the HEAD does start the drain (the tripwire's twin is the head case, so the instrument can fire).
/// The node is booted with an injected `jvmExit`, so a drain running to completion does not halt the test JVM.
class DrainHeadGateWiringBootTest {
    @TempDir
    Path tempDir;

    private static final String LOGGER_NAME = "org.pragmatica.aether";
    private static final String DRAINING = "DrainProcedure: DRAINING";
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration LINE_BOUND = Duration.ofSeconds(20);
    private static final Duration QUIET = Duration.ofSeconds(5);

    private AetherNode node;
    private MessageRouter.DelegateRouter delegateRouter;
    private final AtomicInteger jvmExits = new AtomicInteger();
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture(LOGGER_NAME, Level.INFO, false);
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
    @Disabled("enable with #3980 fix")
    @Timeout(value = 180, unit = SECONDS)
    void aQueuedNodeNamedInTheDrainSet_neverStartsADrainProcedure() {
        boot();
        commitDrainAuthority();
        delegateRouter.route(pingNamingSelf(false));

        await().atMost(LINE_BOUND)
               .untilAsserted(() -> assertThat(node.metricsCollector().commandedDrainNodes())
                   .as("control: the injected ping was processed by ClusterSyncCollector").contains(node.self()));
        // a drain started by the handler logs DRAINING inside the same call that wrote commandedDrainNodes; the quiet period covers a hand-off
        await().during(QUIET)
               .atMost(QUIET.plusSeconds(10))
               .untilAsserted(() -> assertThat(count(DRAINING))
                   .as("#3980 D1: this node is QUEUED behind head d in the ping's view; it must not start a DrainProcedure")
                   .isZero());
        assertThat(jvmExits.get()).as("a queued node must not drain to exit").isZero();
    }

    /// Tripwire for the red above: today the QUEUED node starts its DrainProcedure. When #3980 D1 is fixed this fails: enable the
    /// `@Disabled` test above and delete this one. The head case below is the positive control that the instrument can fire at all.
    @Test
    @Timeout(value = 180, unit = SECONDS)
    void tripwire_today_aQueuedNodeNamedInTheDrainSet_startsADrainProcedure() {
        boot();
        commitDrainAuthority();
        delegateRouter.route(pingNamingSelf(false));

        await().atMost(LINE_BOUND)
               .untilAsserted(() -> assertThat(count(DRAINING))
                   .as("#3980 D1 tripwire: rc6 starts a DrainProcedure on a QUEUED node; if this timed out the head gate landed: "
                       + "enable DrainHeadGateWiringBootTest.aQueuedNodeNamedInTheDrainSet_neverStartsADrainProcedure and delete this tripwire")
                   .isEqualTo(1));
    }

    @Test
    @Timeout(value = 180, unit = SECONDS)
    void control_theViewHeadNamedInTheDrainSet_startsADrainProcedure() {
        boot();
        commitDrainAuthority();
        delegateRouter.route(pingNamingSelf(true));

        await().atMost(LINE_BOUND)
               .untilAsserted(() -> assertThat(count(DRAINING))
                   .as("control: the same ping with this node as the view head starts the drain (the head must still be commanded)")
                   .isEqualTo(1));
    }

    private void boot() {
        delegateRouter = MessageRouter.DelegateRouter.delegate();
        node = AetherNode.aetherNode(minimalConfig(tempDir),
                                      delegateRouter,
                                      NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                      jvmExits::incrementAndGet)
                          .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                          .unwrap();
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void commitDrainAuthority() {
        var leader = node.self();
        var store = node.kvStore();
        KVCommand command = new KVCommand.Put<>(org.pragmatica.cluster.state.kvstore.LeaderKey.INSTANCE,
            new org.pragmatica.cluster.state.kvstore.LeaderValue(leader, 1));
        store.process(store.createBatch(List.of(command)));
        KvDelivery.awaitDelivered(store);
    }

    private static OpenDrain open(NodeId target, boolean started) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 7L, Origin.OPERATOR, started, Option.none(), 1L);
    }

    /// The leader's heartbeat: `drainNodes` is every open entry, the view is [head, queued]; this node is the head or the queued one.
    private ClusterSyncPing pingNamingSelf(boolean selfIsHead) {
        var other = NodeId.nodeId("other-" + UUID.randomUUID()).unwrap();
        var queue = selfIsHead
                    ? List.of(open(node.self(), true), open(other, false))
                    : List.of(open(other, true), open(node.self(), false));
        var drainNodes = selfIsHead
                         ? Set.of(node.self(), other)
                         : Set.of(other, node.self());

        return new ClusterSyncPing(node.self(),
                                   Map.of(),
                                   1L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   drainNodes,
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(5L, queue, List.of())));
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
        var self = NodeId.nodeId("drain-head-gate-boot-" + UUID.randomUUID()).unwrap();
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
