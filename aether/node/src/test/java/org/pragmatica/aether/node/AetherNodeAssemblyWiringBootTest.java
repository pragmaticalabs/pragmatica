// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityKeyspaceRegistrationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SpokesmanKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistrationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityKeyspaceRegistrationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SpokesmanValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistrationValue;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;


/// #2390: the wiring lines of the node assembly, each observed through the booted node. One lone node is booted for the
/// class, on the LEGACY engine so that the committed `NodeArtifactKey` rows are the slice rows; every test drives its own subject (a ghost node id, its own artifact) and names the line it goes red without.
///
/// The DHT runs with replication 2 and read quorum 2, so that a read with a second ring member needs that member's answer.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AetherNodeAssemblyWiringBootTest {
    private static final Duration BOUND = Duration.ofSeconds(60);
    private static final NodeId SELF = NodeId.nodeId("assembly-wiring-boot-test").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:wiring-slice:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("handle").unwrap();

    @TempDir
    static Path tempDir;

    private static AetherNode node;

    @BeforeAll
    static void boot() {
        node = AetherNode.aetherNode(config(),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(timeSpan(30).seconds()).onFailure(cause -> fail("start() must succeed: " + cause.message()));
    }

    @AfterAll
    static void shutDown() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    /// Red without `metricsCollector.setPeerLocallyAlive(...)` (`SwimAssembly`): the collector then calls every peer alive,
    /// including one SWIM has never heard of.
    @Test
    @Order(1)
    void metricsCollector_takesPeerLivenessFromSwim() {
        assertThat(node.metricsCollector().peerLocallyAlive(ghost("never-seen"))).isFalse();
    }

    /// Red without `leaderReconciler.setOwnsActiveSlices(...)` (`TopologyAssembly`): the default says no node owns a slice.
    @Test
    @Order(2)
    @Timeout(value = 90, unit = SECONDS)
    void leaderReconciler_readsSliceOwnershipFromTheCommittedState() {
        var owner = ghost("slice-owner");

        assertThat(ownsActiveSlices(owner)).as("nothing committed for the node").isFalse();
        commit(activeOn(owner, ARTIFACT));
        await().atMost(BOUND).untilAsserted(() -> assertThat(ownsActiveSlices(owner)).isTrue());
    }

    /// Red without `sliceInvoker.setAccessibilityFilter(...)` (`SliceRuntimeAssembly`): an endpoint on a node that is no
    /// member is then selected, and the call fails as undeliverable instead of finding no endpoint.
    @Test
    @Order(3)
    @Timeout(value = 90, unit = SECONDS)
    void sliceInvoker_doesNotSelectAnEndpointOnAnInaccessibleNode() {
        var artifact = Artifact.artifact("org.example:inaccessible-slice:1.0.0").unwrap();

        commit(activeOn(ghost("endpoint-host"), artifact));
        await().atMost(BOUND)
             .untilAsserted(() -> assertThat(node.endpointRegistry().findEndpoints(artifact, METHOD)).isNotEmpty());
        var outcome = node.sliceInvoker().invoke(artifact, METHOD, "request").await(timeSpan(30).seconds());
        String answered = outcome.fold(Cause::message, _ -> "sent");

        assertThat(answered).isEqualTo("No endpoint found for slice/method");
    }

    /// Red without `spi.registerExtension(EntityCheckpointDriver.class, ...)` (`EntityAssembly`): a durable entity is then
    /// provisioned without the node's checkpoint driver. Reads the provider's extension map: observing it through an entity
    /// needs a deployed slice.
    @Test
    @Order(4)
    void resourceProvider_carriesTheCheckpointDriverExtension() {
        var extensions = (Map<?, ?>) field(ResourceProvider.instance().unwrap(),
                                           "runtimeExtensions");

        assertThat(extensions.keySet()).extracting(key -> ((Class<?>) key).getSimpleName())
                  .contains("EntityCheckpointDriver");
    }

    /// Red without the `ValueRemove` route to `EntityOwnershipReconciler#onRegistrationRemoved` (`EntityAssembly`): a
    /// committed removal then waits for the 5 s tick. The first stale registration marks the moment of a tick (the tick
    /// prunes it), so the second is written a full period before the next one.
    @Test
    @Order(5)
    @Timeout(value = 90, unit = SECONDS)
    void removedKeyspaceRegistration_reconcilesOwnershipAtOnce() {
        commit(staleRegistration("tick-marker"));
        awaitPruned("tick-marker", BOUND);
        var other = EntityKeyspaceRegistrationKey.entityKeyspaceRegistrationKey("removed", ghost("departed"));

        commit(staleRegistration("after-removal"),
               put(other, EntityKeyspaceRegistrationValue.entityKeyspaceRegistrationValue(1)),
               new KVCommand.Remove<AetherKey>(other));
        awaitPruned("after-removal", Duration.ofMillis(2_500));
    }

    /// Red without `metricsCollector.setCommunityReportSupplier(...)` (`ClusterBootstrapAssembly`): the collector then
    /// reports no community, whatever the spokesman loop has aggregated.
    @Test
    @Order(6)
    @Timeout(value = 90, unit = SECONDS)
    void metricsCollector_reportsTheCommunitiesTheSpokesmanAggregates() {
        var governor = ghost("governor");

        announceAsLeader("wiring-community", governor);
        commit(put(SpokesmanKey.spokesmanKey(node.self()),
                   SpokesmanValue.spokesmanValue(List.of("wiring-community"),
                                                 Epoch.epoch(1L, 1L, 1L),
                                                 HlcTimestamp.ZERO,
                                                 1L)));
        await().atMost(BOUND).untilAsserted(() -> assertThat(communityReportsAfterPong(governor)).isNotEmpty());
    }

    /// Red without `streamConsumerManager.setOperatorWarningSink(...)` (`StreamAssembly`): the warning of a group with no
    /// live candidate is then dropped. Runs last: it needs the node to be the leader.
    @Test
    @Order(7)
    @Timeout(value = 150, unit = SECONDS)
    void streamConsumerManager_raisesItsWarningsToTheOperator() {
        var artifact = Artifact.artifact("org.example:consumer-slice:1.0.0").unwrap();
        var stream = "wiring-stream";

        electLeader();
        commit(put(StreamConfigKey.streamConfigKey(stream),
                   StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(stream))),
               put(StreamRegistrationKey.streamRegistrationKey(stream, "streams." + stream, artifact, METHOD),
                   StreamRegistrationValue.streamRegistrationValue(node.self(),
                                                                   "wiring-group",
                                                                   false,
                                                                   "java.lang.String")),
               activeOn(ghost("consumer-host"), artifact));
        RaisedWarnings.awaitCodePrefix(node.eventAggregator(), "stream-consumer-no-live-candidate", BOUND);
    }

    /// A governor announcement is applied only inside the committed leader's transaction; a bare put is dropped.
    private void announceAsLeader(String community, NodeId governor) {
        var kvStore = this.<KVStore<AetherKey, AetherValue>> part("kvStore");
        var key = GovernorAnnouncementKey.forCommunity(community);

        electLeader();
        await().atMost(BOUND).until(() -> kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                                                 .isPresent());
        var leader = kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

        commit(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                       "wiring-announcement",
                                                                       leader,
                                                                       List.of(),
                                                                       List.of(new KVCommand.Mutation<>(key,
                                                                                                        Option.none(),
                                                                                                        Option.some(GovernorAnnouncementValue.governorAnnouncementValue(governor,
                                                                                                                                                                        1))))));
        await().atMost(BOUND).untilAsserted(() -> assertThat(kvStore.get(key).isPresent()).isTrue());
    }

    /// A single node with no peer gets no view change to start the election, so the test starts it.
    private void electLeader() {
        var manager = AetherNodeAssemblyWiringBootTest.<LeaderManager> invoke(this.<Object> part("clusterNode"),
                                                                              "leaderManager");

        await().atMost(BOUND).until(() -> elected(manager));
    }

    private static boolean elected(LeaderManager manager) {
        manager.triggerElection();

        return manager.isLeader();
    }

    private static List<?> communityReportsAfterPong(NodeId governor) {
        node.route(new ClusterSyncPong(governor,
                                       MetricObservation.metricObservation(1L, 1L, System.currentTimeMillis(), Map.of()),
                                       1L,
                                       0L,
                                       0L,
                                       0L,
                                       0L,
                                       "ON_DUTY",
                                       List.of(),
                                       List.of(),
                                       List.of(),
                                       Option.none()));

        return node.metricsCollector()
                   .collectCommunityReports();
    }

    private boolean ownsActiveSlices(NodeId owner) {
        Predicate<NodeId> view = invoke(part("leaderReconciler"), "ownsActiveSlicesView");

        return view.test(owner);
    }

    private void awaitPruned(String keyspace, Duration bound) {
        var key = EntityKeyspaceRegistrationKey.entityKeyspaceRegistrationKey(keyspace, node.self());

        await().atMost(bound)
             .pollInterval(Duration.ofMillis(50))
             .untilAsserted(() -> assertThat(node.kvStore().snapshot()).doesNotContainKey(key));
    }

    private static KVCommand<AetherKey> staleRegistration(String keyspace) {
        return put(EntityKeyspaceRegistrationKey.entityKeyspaceRegistrationKey(keyspace, node.self()),
                   EntityKeyspaceRegistrationValue.entityKeyspaceRegistrationValue(1));
    }

    private static KVCommand<AetherKey> activeOn(NodeId host, Artifact artifact) {
        return put(NodeArtifactKey.nodeArtifactKey(host, artifact),
                   NodeArtifactValue.activeNodeArtifactValue(0,
                                                             List.of(METHOD.name())));
    }

    private static KVCommand<AetherKey> put(AetherKey key, AetherValue value) {
        return new KVCommand.Put<AetherKey, AetherValue>(key, value);
    }

    @SafeVarargs
    private static void commit(KVCommand<AetherKey>... commands) {
        node.<Object> apply(List.of(commands))
            .await(timeSpan(30).seconds())
            .onFailure(cause -> fail("the commands must commit: " + cause.message()));
    }

    private static NodeId ghost(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    /// A component of the assembled node that the `AetherNode` interface does not expose.
    private <T> T part(String name) {
        return invoke(node, name);
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(Object target, String name) {
        var result = new AtomicReference<T>();

        try {
            var method = target.getClass().getDeclaredMethod(name);

            method.setAccessible(true);
            result.set((T) method.invoke(target));
        } catch (ReflectiveOperationException e) {
            fail(e);
        }

        return result.get();
    }

    private static Object field(Object target, String name) {
        var result = new AtomicReference<>();

        try {
            var field = target.getClass().getDeclaredField(name);

            field.setAccessible(true);
            result.set(field.get(target));
        } catch (ReflectiveOperationException e) {
            fail(e);
        }

        return result.get();
    }

    private static AetherNodeConfig config() {
        var selfInfo = NodeInfo.nodeInfo(SELF,
                                         nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                               .self(SELF)
                               .coreNodes(List.of(selfInfo))
                               .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.dhtConfig(2, 1, 2).unwrap())
                               .coreMax(1)
                               .appHttp(AppHttpConfig.appHttpConfig())
                               .tls(Option.none())
                               .quicTls(TlsConfig.selfSignedMutual())
                               .certificateProvider(Option.none())
                               .configProvider(Option.some(ConfigurationProvider.builder().build()))
                               .environment(Option.none())
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(HermeticStorage.nodeStorageIn(tempDir, false))
                               .backupConfig(Option.none())
                               .build()
                               .withDeploymentEngine(DeploymentEngine.LEGACY);
    }
}
