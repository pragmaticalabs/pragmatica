// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.TestInstance;
import org.pragmatica.aether.api.ManagementServer;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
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

/// C6-W0 (#3519) runtime identity pin: the node is assembled through the production assembly and the DRAIN channel is
/// read off the live objects, not off the source text. A text pin names a call, not an instance, so a second unwired
/// registry, a bypassed FSM or a `null` that becomes `DrainPort.none()` all survived it. Here:
///  - the port the management server's lifecycle routes hold IS (same instance) the quorum-loss unit's port;
///  - a drain command issued through it reaches the node's own `DrainCommandRegistry` and passes through the node's own
///    membership FSM (the FSM's member state is observed, not a call count);
///  - the quorum-loss inputs carry the node's own KV store and pong fan, which the unit does not read until C6b-4.
/// The assembly-text pins this replaced added no case the runtime reads miss (the one-sink-built-once and
/// no-`DrainPort.none()` pins are implied by identity plus the FSM and registry effect), so none was kept.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NodeDrainPortIdentityBootTest {
    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration AUTHORITY_BOUND = Duration.ofSeconds(30);
    private static final long LEADER_SEQUENCE = 1_000_000L;
    private static final NodeId TARGET = NodeId.nodeId("node-drain-identity-target").unwrap();

    private AetherNode node;
    private NodeId self;
    private AssemblyObserver.QuorumLoss quorumLoss;
    private ManagementServer managementServer;

    @BeforeAll
    void boot() throws IOException {
        var tempDir = Files.createTempDirectory("drain-port-identity");
        self = NodeId.nodeId("drain-port-identity-boot-" + UUID.randomUUID()).unwrap();

        try (var capture = AssemblyObserver.capture()) {
            node = AetherNode.aetherNode(minimalConfig(self, tempDir, ClusterTestPorts.freeTcpAndUdpPort()), () -> {})
                             .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                             .unwrap();
            quorumLoss = capture.quorumLoss();
            managementServer = capture.management();
        }
        node.start()
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: " + cause.message()));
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
    void managementServer_holdsTheQuorumLossUnitsPort_sameInstance() throws Exception {
        assertThat(quorumLoss).as("the quorum-loss unit was observed").isNotNull();
        assertThat(managementServer).as("the management server was observed").isNotNull();

        assertThat(drainPortOf(managementServer)).as("the management server's port is the quorum-loss unit's own")
                                                 .isSameAs(quorumLoss.drain().drainPort());
        assertThat(drainPortOf(managementServer)).as("and it is a registry-backed port, not the no-op")
                                                 .isNotSameAs(NodeLifecycleRoutes.DrainPort.none());
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void drainThroughTheManagementPort_reachesTheNodesRegistry_andPassesThroughItsMembershipFsm() throws Exception {
        var fsm = quorumLoss.inputs().membershipFsm();
        var registry = quorumLoss.inputs().drainCommandRegistry();

        fsm.onMemberDescriptor(NodeInfo.nodeInfo(TARGET, new NodeAddress(TARGET.id(), 6000), Map.of(NodeInfo.LABEL_ROLE, "core")));
        fsm.onSwimHealthy(TARGET, 1L);
        quorumLoss.inputs().swimHealthDetector().bootTokens().onPresent(tokens -> tokens.admit(TARGET, 1L));

        commitLeaderKey(self);

        // The ledger's ACCEPT commits only under committed core authority (a lone node never elects itself, so the fixture commits the
        // LeaderKey naming it, as LeaderKeyCommitWiringBootTest does); until then the writer refuses NOT_ACTIVE and changes nothing.
        await().atMost(AUTHORITY_BOUND)
               .until(() -> drainPortOf(managementServer).request(TARGET)
                                                         .await(START_BOUND)
                                                         .isSuccess());

        assertThat(registry.isDrainRequested(TARGET)).as("the node's own registry holds the command").isTrue();
        assertThat(drainPortOf(managementServer).pending()).as("the port reads the node's own registry").contains(TARGET);
        // The request resolves when the ACCEPT commits; the acknowledging sink tells the FSM from an `onSuccess` handler, which runs
        // on another task and can still be pending when the caller's `await` returns.
        await().atMost(AUTHORITY_BOUND)
               .untilAsserted(() -> assertThat(fsm.memberStates()).as("the node's own FSM saw DrainRequested")
                                                                  .containsEntry(TARGET, "Departing"));
    }

    /// #3980 D1 INV-P': the receiver's process-identity compare reads the booted node's REAL boot token, through the seam `AetherNode` injects (not one a test sets).
    /// A ping whose drain view heads this node with a token that is not its boot token commands no drain; the same head bound to the real token does. The
    /// pings are authorized by a test predicate (a lone node has no leader to sign them) and the drain handler is a counter; the boot-token seam is untouched.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void collectorOfTheBootedNode_refusesAHeadBoundToAnotherBoot_andDrainsOneBoundToTheRealBootToken() {
        var realToken = quorumLoss.inputs().swimHealthDetector().bootTokens().map(BootTokens::self).or(0L);
        var collector = node.metricsCollector();
        var runs = new AtomicInteger();
        var leader = NodeId.nodeId("drain-head-gate-leader").unwrap();

        assertThat(realToken).as("instrument: the node's boot token is known and non-zero").isNotZero();
        collector.setPingAuthority(_ -> true, _ -> true);
        collector.setDrainCommandHandler(runs::incrementAndGet);

        collector.onClusterSyncPing(pingNamingSelf(leader, 1L, realToken + 1));
        assertThat(collector.commandedDrainNodes()).as("instrument: the ping was processed").containsExactly(self);
        assertThat(runs.get()).as("a head bound to another boot is not drained: the seam holds the real token").isZero();

        collector.onClusterSyncPing(pingNamingSelf(leader, 2L, realToken));
        assertThat(runs.get()).as("control: a head bound to the real boot token is drained").isEqualTo(1);
    }

    private ClusterSyncPing pingNamingSelf(NodeId leader, long term, long headToken) {
        var head = OpenDrain.openDrain(self, AcceptId.acceptId(UUID.randomUUID()), headToken, Origin.OPERATOR, false, Option.none(), 1L);

        return new ClusterSyncPing(leader, Map.of(), term, 0L, term, 0L, Set.of(), Map.of(self, 0L), Map.of(), Set.of(), true, true,
                                   DirectoryVersion.NONE, Option.none(), Option.some(DrainView.drainView(term, List.of(head), List.of())));
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void quorumLossInputs_carryTheNodesOwnKvStoreAndPongFan() {
        assertThat(quorumLoss.kvStore()).as("control: the node's KV store local is a real instance").isNotNull();
        assertThat(quorumLoss.pongSignalFan()).as("control: the node's pong fan local is a real instance").isNotNull();
        assertThat(quorumLoss.inputs().kvStore()).as("kvStore input is the node's own").isSameAs(quorumLoss.kvStore());
        assertThat(quorumLoss.inputs().pongSignalFan()).as("pongSignalFan input is the node's own")
                                                       .isSameAs(quorumLoss.pongSignalFan());
    }

    /// The DRAIN channel the server's lifecycle routes hold: both fields are private, and the server exposes no accessor
    /// (adding one for a test would put test surface on the public management API). `ManagementServer` is an interface;
    /// the field lives on its package-private implementation, read through the runtime class.
    private static NodeLifecycleRoutes.DrainPort drainPortOf(ManagementServer server) throws Exception {
        var routes = read(server.getClass(), "nodeLifecycleRoutes", server);

        return (NodeLifecycleRoutes.DrainPort) read(NodeLifecycleRoutes.class, "drainPort", routes);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeaderKey(NodeId leader) {
        var kvStore = node.kvStore();

        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               LeaderValue.leaderValue(leader, LEADER_SEQUENCE)))));
        KvDelivery.awaitDelivered(kvStore);
    }

    private static Object read(Class<?> owner, String fieldName, Object target) throws Exception {
        Field field = owner.getDeclaredField(fieldName);

        field.setAccessible(true);
        return field.get(target);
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
