// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.CommunityPlacementReconciler;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.HierarchyStateWriter;
import org.pragmatica.aether.deployment.cluster.IncarnationGate;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.cluster.NodeLifecycleManager;
import org.pragmatica.aether.deployment.cluster.SourceComputeRegistry;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PlacementOperationPhase;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4284 P1c, I-T on the community path: a join of OLD learned after the community drain of OLD was decided means that no provider terminate of
/// OLD is issued. The enforcer is [IncarnationGate] on a ticket minted at the decision, one gate shared by the topology manager (whose join
/// handler bumps it) and the community actuator. Driven through the PRODUCTION actuator ([TopologyAssembly#placementReconciler]) over the real
/// manager, capacity boundary and source lifecycle manager, down to a provider fake.
///
/// A refused terminate leaves the operation TERMINATING until P4 closes it (design-4226 r6), so the join rows assert only that the provider was not
/// asked. The controls, where nothing joined after the decision, assert the terminate and COMPLETE.
@Timeout(60)
class CommunityPlacementTerminateGateTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId OLD = new NodeId("old");
    private static final NodeId TARGET = new NodeId("target");
    private static final SourceName POOL = SourceName.sourceName("pool").unwrap();
    private static final String BINDING = "binding";
    private static final String COMMUNITY = "stable";
    private static final String OPERATION = "operation-1";
    private static final InstanceId OLD_INSTANCE = new InstanceId("old-instance");
    private static final AetherKey.CommunityPlacementOperationKey OPERATION_KEY = new AetherKey.CommunityPlacementOperationKey(COMMUNITY);
    private static final TimeSpan BOUND = timeSpan(10).seconds();
    /// AWAITING_READY to a settled operation takes three passes; the rest repeat the settled one, so a refused terminate is retried too.
    private static final int PASSES = 5;
    private static final String CONFIG = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.pool]
        type = "forge"
        zones = ["old", "new"]
        [source.pool.core]
        count = 3
        [source.pool.worker]
        count = 1
        [community.stable]
        target_size = 1
        [community.stable.placement.destination]
        source = "pool"
        zone = "new"
        """;

    /// Which reconciler drives the operation after a leader change: a node that led before keeps its object (and whatever it held), another has none.
    enum NextLeader { SAME_RECONCILER, NEW_RECONCILER }

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
    private final HlcClock hlcClock = HlcClock.hlcClock(CORE);
    private final IncarnationGate gate = IncarnationGate.incarnationGate(System::nanoTime, (_, _) -> {}, OperatorWarningSink::logOnly);
    private final OldInstanceProvider provider = new OldInstanceProvider();
    private final SourceComputeRegistry registry = new SourceComputeRegistry() {
        @Override
        public Result<ComputeProvider> resolve(SourceName source) {
            return Result.success(provider);
        }

        @Override
        public Result<ComputeProvider> resolve(SourceName source, String expectedBinding) {
            return Result.success(provider);
        }

        @Override
        public Result<String> binding(SourceName source) {
            return Result.success(BINDING);
        }
    };
    private final CapacityControlledLifecycle lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(NodeLifecycleManager.nodeLifecycleManager(registry,
                                                                                                                                                            _ -> Result.success(POOL),
                                                                                                                                                            Option.none(),
                                                                                                                                                            Option.none()),
                                                                                                                  CORE,
                                                                                                                  store,
                                                                                                                  this::apply,
                                                                                                                  () -> true,
                                                                                                                  () -> 5);
    /// The phases the operation was committed in, in order.
    private final List<PlacementOperationPhase> phases = new CopyOnWriteArrayList<>();
    /// Runs once, just before the DRAIN_REQUESTED transaction is applied: after the decision, before its commit is learned.
    private final AtomicReference<Runnable> beforeDrainRequested = new AtomicReference<>(() -> {});
    /// Set: the DRAIN_REQUESTED transaction is applied, but its answer never reaches the reconciler.
    private final AtomicBoolean loseDrainAnswer = new AtomicBoolean();
    private final AtomicInteger terminatingListings = new AtomicInteger();
    private ClusterTopologyManager manager;
    private CommunityPlacementReconciler reconciler;

    @BeforeEach
    void setUp() {
        seedAwaitingReady();
        manager = manager();
        manager.activate();
        reconciler = productionReconciler();
    }

    @AfterEach
    void tearDown() {
        manager.deactivate();
    }

    // --- the join rows (I-T) -------------------------------------------------------------------------------------------------------------

    @Test
    void joinAfterTheDrainWasDecided_neverTerminates() {
        decideDrain();
        joinOld();
        acknowledgeDrain();
        runPasses();

        assertNoTerminate();
    }

    @Test
    void joinAfterTheDrainWasAcknowledged_neverTerminates() {
        decideDrain();
        acknowledgeDrain();
        joinOld();
        runPasses();

        assertNoTerminate();
    }

    /// The ticket is minted at the decision, not after its commit: a mint in the commit's continuation would read the incarnation of the join.
    @Test
    void joinWhileTheDrainDecisionCommits_neverTerminates() {
        beforeDrainRequested.set(this::joinOld);
        decideDrain();
        assertThat(incarnationOfOld()).as("control: the join happened inside the commit").isEqualTo(1L);
        acknowledgeDrain();
        runPasses();

        assertNoTerminate();
    }

    /// The new tenure holds no ticket it could use (none, or one of the ended tenure), so it goes by the baseline: any join it saw refuses.
    @ParameterizedTest
    @EnumSource(NextLeader.class)
    void joinAfterALeaderChange_neverTerminates(NextLeader next) {
        decideDrain();
        changeLeader(next);
        joinOld();
        acknowledgeDrain();
        runPasses();

        assertNoTerminate();
    }

    /// The terminate looks the instance up before it asks the provider: a join learned in that window refuses the call as well.
    @Test
    void joinWhileTheInstanceIsResolved_neverTerminates() {
        decideDrain();
        acknowledgeDrain();
        provider.beforeListing.set(this::joinOldAtTheResolveListing);
        runPasses();
        assertThat(incarnationOfOld()).as("control: the join happened inside the terminate's lookup").isEqualTo(1L);

        assertNoTerminate();
    }

    /// The decision is committed but its answer is lost, so the reconciler holds no ticket for it: the baseline refuses any join of the tenure.
    @Test
    void joinAfterADecisionWhoseAnswerWasLost_neverTerminates() {
        loseDrainAnswer.set(true);
        decideDrain();
        joinOld();
        acknowledgeDrain();
        runPasses();

        assertNoTerminate();
    }

    // --- the controls ---------------------------------------------------------------------------------------------------------------------

    @Test
    void noJoin_terminatesOldOnce_andCompletes() {
        decideDrain();
        acknowledgeDrain();
        runPasses();

        assertTerminatedOnceAndComplete();
    }

    @Test
    void joinBeforeTheDecision_terminatesOldOnce_andCompletes() {
        joinOld();
        decideDrain();
        acknowledgeDrain();
        runPasses();

        assertTerminatedOnceAndComplete();
    }

    @Test
    void decisionWhoseAnswerWasLost_withoutAJoin_terminatesOldOnce_andCompletes() {
        loseDrainAnswer.set(true);
        decideDrain();
        acknowledgeDrain();
        runPasses();

        assertTerminatedOnceAndComplete();
    }

    /// Red when: a ticket held from the ended tenure is used, or no ticket is a refusal: the operation would never finish.
    @ParameterizedTest
    @EnumSource(NextLeader.class)
    void leaderChangeWithoutAJoin_terminatesOldOnce_andCompletes(NextLeader next) {
        decideDrain();
        changeLeader(next);
        acknowledgeDrain();
        runPasses();

        assertTerminatedOnceAndComplete();
    }

    // --- steps ----------------------------------------------------------------------------------------------------------------------------

    private void decideDrain() {
        pass();
        assertThat(phases).as("fixture: the drain of OLD is decided").containsExactly(PlacementOperationPhase.DRAIN_REQUESTED);
        assertThat(provider.terminated).as("fixture: nothing is terminated before the drain is acknowledged").isEmpty();
    }

    private void acknowledgeDrain() {
        assertThat(reconciler.onDrainCompleted(OLD, OPERATION).await(BOUND).unwrap()).as("fixture: the acknowledgement is accepted").isTrue();
        assertThat(phases).contains(PlacementOperationPhase.DRAINED);
    }

    private void joinOld() {
        var before = incarnationOfOld();

        manager.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(OLD, "worker", hlcClock.now()));
        assertThat(incarnationOfOld()).as("control: the manager's join handler bumped the shared gate").isEqualTo(before + 1);
    }

    /// In TERMINATING the first listing answers whether the instance still exists, the second one is the terminate's own lookup.
    private void joinOldAtTheResolveListing() {
        if (phases.contains(PlacementOperationPhase.TERMINATING) && terminatingListings.incrementAndGet() == 2) {
            joinOld();
        }
    }

    private long incarnationOfOld() {
        return gate.decide(OLD, Option.none()).incarnation();
    }

    /// The manager's tenure ends and the next one begins under a new leader value. The activation runs a pass of the installed reconciler itself.
    private void changeLeader(NextLeader next) {
        manager.deactivate();
        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 2)));
        if (next == NextLeader.NEW_RECONCILER) {
            reconciler = productionReconciler();
        }

        manager.activate();
    }

    private void runPasses() {
        for (var i = 0; i < PASSES && !phases.contains(PlacementOperationPhase.COMPLETE); i++) {
            pass();
        }
    }

    private void pass() {
        reconciler.reconcile().await(BOUND).unwrap();
    }

    private void assertNoTerminate() {
        assertThat(phases).as("control: the operation reached the terminate step").contains(PlacementOperationPhase.TERMINATING);
        assertThat(provider.terminated).as("I-T: OLD joined after its drain was decided, so the provider is not asked to terminate it").isEmpty();
    }

    private void assertTerminatedOnceAndComplete() {
        assertThat(provider.terminated).as("no join after the decision: OLD is terminated once").containsExactly(OLD_INSTANCE);
        assertThat(phases).last().isEqualTo(PlacementOperationPhase.COMPLETE);
    }

    // --- fixture --------------------------------------------------------------------------------------------------------------------------

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        var committing = commands.stream().flatMap(CommunityPlacementTerminateGateTest::phasesOf).toList();

        if (committing.contains(PlacementOperationPhase.DRAIN_REQUESTED)) {
            beforeDrainRequested.getAndSet(() -> {}).run();
        }

        var results = store.<Object> process(store.createBatch(commands));

        committing.stream()
                  .filter(phase -> storedPhase().filter(phase::equals).isPresent())
                  .filter(phase -> phases.isEmpty() || phases.getLast() != phase)
                  .forEach(phases::add);

        return committing.contains(PlacementOperationPhase.DRAIN_REQUESTED) && loseDrainAnswer.getAndSet(false)
               ? Causes.cause("the answer of the drain decision was lost").promise()
               : Promise.success(results);
    }

    private Option<PlacementOperationPhase> storedPhase() {
        return store.getTyped(OPERATION_KEY, CommunityPlacementOperationValue.class).map(CommunityPlacementOperationValue::phase);
    }

    private static Stream<PlacementOperationPhase> phasesOf(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               ? transaction.mutations()
                            .stream()
                            .flatMap(mutation -> mutation.replacement().stream())
                            .filter(CommunityPlacementOperationValue.class::isInstance)
                            .map(CommunityPlacementOperationValue.class::cast)
                            .map(CommunityPlacementOperationValue::phase)
               : Stream.empty();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void seed(KVCommand command) {
        store.process(store.createBatch(List.of(command)));
    }

    /// A leader-authorized value is refused as a plain put: it is seeded the way a leader commits it, a transaction creating it.
    private void create(AetherKey key, AetherValue value) {
        seed(new KVCommand.LeaderTransaction<>(key,
                                               UUID.randomUUID().toString(),
                                               new LeaderValue(CORE, 1),
                                               List.of(),
                                               List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key, Option.none(), Option.some(value)))));
        assertThat(store.get(key).isPresent()).as("fixture: %s is seeded", key).isTrue();
    }

    private void seedWorker(NodeId node, String zone, String instanceId) {
        seed(new KVCommand.Put<>(new AetherKey.ActivationDirectiveKey(node),
                                 new AetherValue.ActivationDirectiveValue(AetherValue.ActivationDirectiveValue.WORKER, COMMUNITY, "")));
        seed(new KVCommand.Put<>(new AetherKey.NodePlacementKey(node),
                                 new AetherValue.NodePlacementValue(POOL.value(), Option.some(zone), instanceId)));
    }

    /// OLD is being replaced by TARGET, which is created, placed and ready: the next pass decides the drain of OLD.
    private void seedAwaitingReady() {
        var leader = new LeaderValue(CORE, 1);
        var now = System.currentTimeMillis();

        seed(new KVCommand.Put<>(LeaderKey.INSTANCE, leader));
        seed(new KVCommand.Put<>(AetherKey.ClusterConfigKey.CURRENT,
                                 new AetherValue.ClusterConfigValue(Option.some(CONFIG), "test", "1.0.0", List.of(), 3, 3, "forge", 1, 0)));
        seedWorker(OLD, "old", OLD_INSTANCE.value());
        seedWorker(TARGET, "new", "target-instance");
        create(AetherKey.CapacityLedgerKey.INSTANCE, new AetherValue.CapacityLedgerValue(1, 1, true));
        create(new AetherKey.CapacityReservationKey(OLD),
               new AetherValue.CapacityReservationValue(POOL.value(), BINDING, "worker", AetherValue.CapacityReservationPhase.OBSERVED));
        create(OPERATION_KEY,
               new CommunityPlacementOperationValue(OPERATION,
                                                    COMMUNITY,
                                                    TARGET,
                                                    POOL.value(),
                                                    Option.some("new"),
                                                    BINDING,
                                                    Option.some(OLD),
                                                    POOL.value(),
                                                    PlacementOperationPhase.AWAITING_READY,
                                                    leader,
                                                    now,
                                                    now,
                                                    ""));
    }

    /// The reconciler the node builds, over this fixture's manager and lifecycle; it installs itself into the manager.
    @SuppressWarnings("unchecked")
    private CommunityPlacementReconciler productionReconciler() {
        var config = mock(AetherNodeConfig.class);
        RabiaNode<KVCommand<AetherKey>> clusterNode = mock(RabiaNode.class, RETURNS_DEEP_STUBS);

        when(config.self()).thenReturn(CORE);
        when(config.autoHeal()).thenReturn(AutoHealConfig.DEFAULT);
        // The drain request to OLD: `Promise` is sealed, so a deep stub cannot answer it.
        var network = clusterNode.network();

        doReturn(Promise.success(new WriteOutcome.Sent(OLD))).when(network).send(any(), any());

        return TopologyAssembly.placementReconciler(new TopologyAssembly.PlacementReconcilerInputs(config,
                                                                                                   store,
                                                                                                   clusterNode,
                                                                                                   hlcClock,
                                                                                                   new AtomicReference<>(),
                                                                                                   lifecycle,
                                                                                                   DeploymentMap.deploymentMap(),
                                                                                                   () -> Set.of(TARGET),
                                                                                                   Set::of,
                                                                                                   () -> true,
                                                                                                   this::apply,
                                                                                                   mock(DrainAssembly.Infrastructure.class),
                                                                                                   manager,
                                                                                                   mock(ClusterEventAggregator.class),
                                                                                                   OperatorWarningSink.logOnly(),
                                                                                                   gate));
    }

    private ClusterTopologyManager manager() {
        var self = NodeInfo.nodeInfo(CORE, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(CORE, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var snapshotSource = new EmptySnapshotSource();
        var router = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var built = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                  lifecycle,
                                                                  AutoHealConfig.DEFAULT,
                                                                  DeploymentMap.deploymentMap(),
                                                                  snapshotSource,
                                                                  Option::none,
                                                                  this::apply,
                                                                  () -> AetherValue.ClusterPhase.NORMAL,
                                                                  DrainSink.synchronous(_ -> {}, _ -> {}),
                                                                  _ -> {},
                                                                  Option::none,
                                                                  Option::none,
                                                                  MembershipLiveness.UNWIRED,
                                                                  gate);

        built.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> store.getTyped(LeaderKey.INSTANCE, LeaderValue.class),
                                                                                store::get,
                                                                                this::apply));

        return built;
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});

        return router;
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
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// Lists the one instance of OLD by its node-id tag until it is terminated, and records every terminate.
    private static final class OldInstanceProvider implements ComputeProvider {
        private static final String NODE_ID_TAG = "aether.node-id";

        private final List<InstanceId> terminated = new CopyOnWriteArrayList<>();
        private final AtomicReference<Runnable> beforeListing = new AtomicReference<>(() -> {});

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            terminated.add(instanceId);

            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            beforeListing.get().run();

            return Promise.success(terminated.contains(OLD_INSTANCE) ? List.of() : List.of(oldInstance()));
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            return OLD.id().equals(tagFilter.get(NODE_ID_TAG)) ? listInstances() : Promise.success(List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return EnvironmentError.instanceNotFound(instanceId).promise();
        }

        private static InstanceInfo oldInstance() {
            return new InstanceInfo(OLD_INSTANCE,
                                    InstanceStatus.RUNNING,
                                    List.of(),
                                    InstanceType.ON_DEMAND,
                                    Map.of(NODE_ID_TAG, OLD.id(), "aether-role", "worker"),
                                    Option.some(OLD.id()),
                                    Option.none());
        }
    }
}
