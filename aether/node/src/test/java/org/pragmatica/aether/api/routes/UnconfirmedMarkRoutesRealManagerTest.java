// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.api.routes.UnconfirmedMarkRoutes.ClearRequest;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ActionResult;
import org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.UnconfirmedClearRefusal;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.HierarchyStateWriter;
import org.pragmatica.aether.deployment.cluster.IncarnationGate;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.cluster.NodeAction;
import org.pragmatica.aether.deployment.cluster.NodeLifecycleManager;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #2146: the operator's clear, entered through the route as [UnconfirmedMarkRoutesTest] enters it, against a real [ClusterTopologyManager] whose
/// capacity reservation records an instance. The operator attests an id that is gone; only the recorded instance differs between the two cases.
/// The manager's fixtures are those of `ClusterTopologyManagerClearUnconfirmedProviderTest` (aether-deployment), repeated here because the route lives
/// in this module and that module's test classes are private to it.
class UnconfirmedMarkRoutesRealManagerTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId RETIRED = nodeId("core-old").unwrap();
    private static final String ATTESTED = "i-gone";
    private static final String RECORDED = "i-1";
    private static final String BINDING = "binding";

    private static final UnconfirmedTerminationValue MARK = new UnconfirmedTerminationValue("test mark", false, false);

    private static final UnconfirmedTerminationKey MARK_KEY = new UnconfirmedTerminationKey(RETIRED);
    private static final CapacityReservationKey RESERVATION_KEY = new CapacityReservationKey(RETIRED);

    private KVStore<AetherKey, AetherValue> kvStore;
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                               new LeaderValue(SELF, 1)))));
        commandApplier = commands -> Promise.success(kvStore.<Object> process(kvStore.createBatch(commands)));
        create(MARK_KEY, MARK);
        create(RESERVATION_KEY,
               new CapacityReservationValue(SourceName.DEFAULT.value(),
                                            BINDING,
                                            "core",
                                            CapacityReservationPhase.OBSERVED,
                                            some(RECORDED)));
        create(CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(1, 1, true));
    }

    @Test
    void clearRoute_whileTheRecordedInstanceRuns_isRefusedNamingIt_andKeepsTheMarkAndTheSlot() {
        var provider = new RecordingProvider(Map.of(RECORDED, running(RECORDED)));
        var response = routes(provider).clear(RETIRED.id(), new ClearRequest(ATTESTED, some(false))).await();

        assertThat(response.onFailure(this::assertRefusedForTheRecordedInstance).isFailure()).as("the clear must be refused")
                  .isTrue();
        assertThat(kvStore.get(MARK_KEY).isPresent()).as("the mark stays").isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isPresent()).as("the slot stays held").isTrue();
    }

    @Test
    void clearRoute_whenTheRecordedInstanceIsGone_succeeds_andFreesTheSlot() {
        var provider = new RecordingProvider(Map.of());
        var response = routes(provider).clear(RETIRED.id(), new ClearRequest(ATTESTED, some(false))).await();

        response.onFailure(cause -> fail(cause.message()))
                .onSuccess(body -> assertThat(body).isEqualTo(new UnconfirmedMarkRoutes.ClearResponse(RETIRED.id(),
                                                                                                      ATTESTED,
                                                                                                      "unknown",
                                                                                                      false)));
        assertThat(provider.reads()).as("the recorded instance was asked about").contains(RECORDED);
        assertThat(kvStore.get(MARK_KEY).isEmpty()).as("the mark is deleted").isTrue();
        assertThat(kvStore.get(RESERVATION_KEY).isEmpty()).as("the slot is freed").isTrue();
    }

    private void assertRefusedForTheRecordedInstance(Cause cause) {
        assertThat(cause).isInstanceOf(ManagementServerError.Conflict.class);
        assertThat(((HttpStatusAware) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((ManagementServerError.Conflict) cause).detail()).isEqualTo(new UnconfirmedClearRefusal.InstanceStillListed(RETIRED,
                                                                                                                                RECORDED,
                                                                                                                                "RUNNING"));
        assertThat(cause.message()).contains(RECORDED);
    }

    /// A leader-authorized value is refused as a plain put: it is seeded the way a leader commits it, a transaction creating it.
    private void create(AetherKey key, AetherValue value) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(key,
                                                                                             UUID.randomUUID().toString(),
                                                                                             new LeaderValue(SELF, 1),
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(key,
                                                                                                                              none(),
                                                                                                                              some(value)))))));
        assertThat(kvStore.get(key).isPresent()).as("fixture: %s is seeded", key).isTrue();
    }

    private UnconfirmedMarkRoutes routes(ComputeProvider provider) {
        var manager = manager(provider);
        var node = mock(ManageableNode.class);

        when(node.clusterTopologyManager()).thenReturn(some(manager));

        return UnconfirmedMarkRoutes.unconfirmedMarkRoutes(() -> node);
    }

    private ClusterTopologyManager manager(ComputeProvider provider) {
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var snapshotSource = new EmptySnapshotSource();
        var router = quietRouter();
        var observer = TopologyObserver.topologyObserver(config,
                                                         router,
                                                         snapshotSource,
                                                         TopologyObserver.NEVER_DECOMMISSIONED,
                                                         router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(),
                                                     AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT)
                                     .unwrap();
        var lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(new ProviderLifecycle(provider),
                                                                                SELF,
                                                                                kvStore,
                                                                                commandApplier,
                                                                                () -> true,
                                                                                () -> 5);
        var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    lifecycle,
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshotSource,
                                                                    Option::none,
                                                                    commandApplier,
                                                                    () -> ClusterPhase.NORMAL,
                                                                    DrainSink.synchronous(_ -> {},
                                                                                          _ -> {}),
                                                                    _ -> {},
                                                                    Option::none,
                                                                    Option::none,
                                                                    MembershipLiveness.UNWIRED,
                                                                    IncarnationGate.incarnationGate(System::nanoTime,
                                                                                                    (_, _) -> {},
                                                                                                    OperatorWarningSink::logOnly));

        manager.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> some(new LeaderValue(SELF, 1)),
                                                                                  kvStore::get,
                                                                                  commandApplier));
        manager.setUnconfirmedMarks(() -> Map.of(RETIRED, MARK));
        manager.activate();

        return manager;
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class,
                        _ -> {});

        return router;
    }

    private static InstanceInfo running(String id) {
        return new InstanceInfo(new InstanceId(id),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of(),
                                none(),
                                none());
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @NullReturn
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    private static final class EmptySnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// The account the reservation was made in, served by one provider.
    private record ProviderLifecycle(ComputeProvider provider) implements NodeLifecycleManager {
        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return EnvironmentError.operationNotSupported("terminateNode").promise();
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source) {
            return provider.listInstances();
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source, String expectedBinding) {
            return provider.listInstances();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
            return provider.instanceStatus(instanceId);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
            return provider.instanceStatus(instanceId);
        }

        @Override
        public Result<String> sourceBinding(SourceName source) {
            return success(BINDING);
        }
    }

    /// Lists nothing (the recorded instance carries no label), answers a by-id read from `instances` (any other id is not found) and keeps the ids asked.
    private record RecordingProvider(Map<String, InstanceInfo> instances, List<String> reads) implements ComputeProvider {
        RecordingProvider(Map<String, InstanceInfo> instances) {
            this(instances, new CopyOnWriteArrayList<>());
        }

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            return EnvironmentError.operationNotSupported("terminate").promise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            reads.add(instanceId.value());

            return option(instances.get(instanceId.value())).async(EnvironmentError.instanceNotFound(instanceId));
        }
    }
}
