// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal.NotReserved;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal.Reason;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeleteRefusal.Refused;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.MachineDeletion;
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
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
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
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The operator's delete of a machine, over the real capacity boundary and the real store. The invariant: the provider is never asked to terminate the
/// machine of a member, of a node that shows life or of a node with an open drain, whatever changes between the check and the call.
@SuppressWarnings({"rawtypes", "unchecked"})
class ClusterTopologyManagerDeleteMachineTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId NEXT = nodeId("node-next").unwrap();
    private static final NodeId REMOVED = nodeId("core-old").unwrap();
    private static final NodeInfo INFO_SELF = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
    private static final NodeInfo INFO_NEXT = NodeInfo.nodeInfo(NEXT, NodeAddress.nodeAddress("localhost", 5001).unwrap());
    private static final CapacityReservationKey RESERVATION_KEY = new CapacityReservationKey(REMOVED);
    private static final String BINDING = "binding";
    private static final String MACHINE = "i-1";
    private static final String OPERATOR = "alice";

    private final List<OperatorWarning> events = new CopyOnWriteArrayList<>();
    private final Set<NodeId> live = ConcurrentHashMap.newKeySet();
    private final Set<NodeId> tracked = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Option<String>> retirementRefusal = new AtomicReference<>(Option.none());
    private final AtomicReference<Option<DrainLedger>> drains = new AtomicReference<>(Option.none());
    private final Account account = new Account();
    /// Run once, right before the first transaction that writes DELETING, or right before the first one that only checks.
    private Runnable beforeDeleting = () -> {};
    private Runnable beforeWitness = () -> {};
    private KVStore<AetherKey, AetherValue> kvStore;
    private ClusterTopologyManager manager;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        lead(SELF, 1);
        seed(CapacityLedgerKey.INSTANCE, Option.none(), new CapacityLedgerValue(1, 1, true));
        manager = managerOn(SELF);
    }

    @Test
    void deleteMachine_deletesTheMachine_closesTheRecord_andNamesTheOperator() {
        reserve(AdmissionState.ADMITTED);

        assertThat(delete().unwrap()).isEqualTo(MachineDeletion.DELETED);
        assertThat(account.terminated).containsExactly(MACHINE);
        assertThat(account.admissionAtTerminate).containsExactly(AdmissionState.DELETING);
        assertThat(reservation().isPresent()).isFalse();
        assertThat(events).anySatisfy(event -> {
            assertThat(event.code()).isEqualTo(OperatorWarningCode.NODE_MACHINE_DELETE);
            assertThat(event.message()).contains(OPERATOR).contains(REMOVED.id());
        });
    }

    @Test
    void deleteMachine_isNotFound_withoutAReservation() {
        assertRefused(NotReserved.notReserved(REMOVED));
    }

    @Test
    void deleteMachine_isRefused_forATrackedMember() {
        reserve(AdmissionState.ADMITTED);
        tracked.add(REMOVED);

        assertRefused(Refused.refused(REMOVED, Reason.MEMBER));
        assertThat(admission()).isEqualTo(AdmissionState.ADMITTED);
    }

    @Test
    void deleteMachine_isRefused_forAVoterThatMembershipNoLongerTracks() {
        reserve(AdmissionState.ADMITTED);
        retirementRefusal.set(Option.some("still a voter"));

        assertRefused(Refused.refused(REMOVED, Reason.MEMBER));
        assertThat(admission()).isEqualTo(AdmissionState.ADMITTED);
    }

    @Test
    void deleteMachine_isRefused_forANodeThatShowsLife() {
        reserve(AdmissionState.ADMITTED);
        live.add(REMOVED);

        assertRefused(Refused.refused(REMOVED, Reason.LIVE));
        assertThat(admission()).isEqualTo(AdmissionState.ADMITTED);
    }

    @Test
    void deleteMachine_isRefused_whileADrainIsOpen() {
        reserve(AdmissionState.ADMITTED);
        openDrain();

        assertRefused(Refused.refused(REMOVED, Reason.DRAIN_OPEN));
        assertThat(admission()).isEqualTo(AdmissionState.ADMITTED);
    }

    @Test
    void deleteMachine_isRefused_forAMachineTheClusterDidNotCreate() {
        seed(RESERVATION_KEY, Option.none(), reservationValue("", AdmissionState.ADMITTED));

        assertRefused(Refused.refused(REMOVED, Reason.NOT_PROVISIONED));
    }

    @Test
    void deleteMachine_ofAMachineTheClusterDidNotCreate_saysWhereToRemoveIt_andWhenItsPlaceIsFree() {
        seed(RESERVATION_KEY, Option.none(), reservationValue("", AdmissionState.ADMITTED));

        delete().onSuccess(done -> Assertions.fail("not refused: " + done))
                .onFailure(cause -> assertThat(cause.message()).contains("the cluster did not create it")
                                                               .contains("Remove it where it was started")
                                                               .contains("its place becomes free when the node has left"));
    }

    @Test
    void theReservationOfAMachineTheClusterDidNotCreate_endsWhenTheNodeLeaves_withoutAProviderCall() {
        seed(RESERVATION_KEY, Option.none(), reservationValue("", AdmissionState.ADMITTED));

        manager.onMembershipDecision(MembershipDecision.nodeRemoved(REMOVED, List.of(SELF)));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(reservation().isPresent()).isFalse());
        assertThat(kvStore.getTyped(CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).as("its slot is returned").isZero();
        assertThat(account.terminated).as("the provider is not asked").isEmpty();
    }

    @Test
    void deleteMachine_keepsTheMachine_whenTheNodeRejoinsAfterDeletingIsCommitted() {
        reserve(AdmissionState.ADMITTED);
        beforeWitness = () -> live.add(REMOVED);

        assertRefused(Refused.refused(REMOVED, Reason.LIVE));
    }

    @Test
    void deleteMachine_keepsTheMachine_whenTheNodeBecomesAMemberAfterDeletingIsCommitted() {
        reserve(AdmissionState.ADMITTED);
        beforeWitness = () -> tracked.add(REMOVED);

        assertRefused(Refused.refused(REMOVED, Reason.MEMBER));
    }

    @Test
    void deleteMachine_keepsTheMachine_whenADrainOpensAfterDeletingIsCommitted() {
        reserve(AdmissionState.ADMITTED);
        beforeWitness = this::openDrain;

        assertRefused(Refused.refused(REMOVED, Reason.DRAIN_OPEN));
    }

    /// The node is let in between the read of its reservation and the commit of DELETING: that commit is refused, and so is the delete.
    @Test
    void deleteMachine_keepsTheMachine_whenTheReservationChangesBeforeDeletingIsCommitted() {
        reserve(AdmissionState.NOT_ADMITTED);
        beforeDeleting = () -> admissionTo(AdmissionState.ADMITTED);

        assertRefused(Refused.refused(REMOVED, Reason.CHANGED));
        assertThat(admission()).isEqualTo(AdmissionState.ADMITTED);
    }

    @Test
    void deleteMachine_afterALeaderChange_isFinishedByTheNextLeader() {
        reserve(AdmissionState.ADMITTED);
        beforeWitness = () -> lead(NEXT, 2);

        delete().onSuccess(done -> Assertions.fail("not refused: " + done));
        assertThat(account.terminated).isEmpty();
        assertThat(admission()).isEqualTo(AdmissionState.DELETING);

        manager = managerOn(NEXT);
        assertThat(delete().unwrap()).isEqualTo(MachineDeletion.DELETED);
        assertThat(account.terminated).containsExactly(MACHINE);
        assertThat(reservation().isPresent()).isFalse();
    }

    @Test
    void deleteMachine_repeatedWhileTheProviderStillListsTheMachine_closesTheRecordOnceItIsGone() {
        reserve(AdmissionState.ADMITTED);
        account.lagging.set(true);

        assertThat(delete().unwrap()).isEqualTo(MachineDeletion.DELETING);
        assertThat(admission()).isEqualTo(AdmissionState.DELETING);
        account.running.set(false);
        assertThat(delete().unwrap()).isEqualTo(MachineDeletion.DELETED);
        assertThat(account.terminated).containsExactly(MACHINE);
        assertThat(reservation().isPresent()).isFalse();
        assertRefused(NotReserved.notReserved(REMOVED), 1);
    }

    @Test
    void deleteMachine_ofAMachineAlreadyGone_closesTheRecord_withoutATerminate() {
        reserve(AdmissionState.ADMITTED);
        account.running.set(false);

        assertThat(delete().unwrap()).isEqualTo(MachineDeletion.DELETED);
        assertThat(account.terminated).isEmpty();
        assertThat(reservation().isPresent()).isFalse();
    }

    private Result<MachineDeletion> delete() {
        return manager.deleteMachine(REMOVED, OPERATOR).await();
    }

    private void assertRefused(Cause expected) {
        assertRefused(expected, 0);
    }

    private void assertRefused(Cause expected, int terminatedBefore) {
        delete().onSuccess(done -> Assertions.fail("not refused: " + done))
                .onFailure(cause -> assertThat(cause).isEqualTo(expected));
        assertThat(account.terminated).as("the provider is not asked").hasSize(terminatedBefore);
    }

    private void openDrain() {
        drains.set(Option.some(new DrainLedger(List.of(OpenDrain.openDrain(REMOVED,
                                                                           new AcceptId(1, 1),
                                                                           7,
                                                                           Origin.OPERATOR,
                                                                           true,
                                                                           Option.none(),
                                                                           1)),
                                               List.of(),
                                               List.of(),
                                               List.of())));
    }

    private void lead(NodeId leader, long term) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(leader, term)))));
    }

    private LeaderValue leader() {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();
    }

    private void reserve(AdmissionState admission) {
        seed(RESERVATION_KEY, Option.none(), reservationValue(BINDING, admission));
    }

    private static CapacityReservationValue reservationValue(String binding, AdmissionState admission) {
        return new CapacityReservationValue(SourceName.DEFAULT.value(),
                                            binding,
                                            "core",
                                            CapacityReservationPhase.OBSERVED,
                                            Option.some(MACHINE)).withAdmission(admission);
    }

    private void admissionTo(AdmissionState next) {
        var read = reservation().unwrap();

        seed(RESERVATION_KEY, Option.some(read), read.withAdmission(next));
    }

    private Option<CapacityReservationValue> reservation() {
        return kvStore.getTyped(RESERVATION_KEY, CapacityReservationValue.class);
    }

    private AdmissionState admission() {
        return reservation().unwrap().admission();
    }

    private void seed(AetherKey key, Option<AetherValue> before, AetherValue after) {
        kvStore.process(kvStore.createBatch((List) List.of(new KVCommand.LeaderTransaction<>(key,
                                                                                             UUID.randomUUID().toString(),
                                                                                             leader(),
                                                                                             List.of(),
                                                                                             List.of(new KVCommand.Mutation<>(key,
                                                                                                                              before,
                                                                                                                              Option.some(after)))))));
        assertThat(kvStore.get(key).unwrap()).as("fixture: %s is committed", key).isEqualTo(after);
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        if (commands.stream().anyMatch(ClusterTopologyManagerDeleteMachineTest::isWitness)) {
            var run = beforeWitness;
            beforeWitness = () -> {};
            run.run();
        }
        if (commands.stream().anyMatch(ClusterTopologyManagerDeleteMachineTest::writesDeleting)) {
            var run = beforeDeleting;
            beforeDeleting = () -> {};
            run.run();
        }
        return Promise.success(kvStore.<Object> process(kvStore.createBatch(commands)));
    }

    private static boolean isWitness(KVCommand<?> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction && transaction.mutations().isEmpty();
    }

    /// Read from the value: the text of a mutation does not show it.
    private static boolean writesDeleting(KVCommand<?> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               && transaction.mutations().stream().anyMatch(mutation -> isDeleting(mutation.replacement()));
    }

    private static boolean isDeleting(Option<?> replacement) {
        return replacement.filter(value -> value instanceof CapacityReservationValue next && next.admission() == AdmissionState.DELETING)
                          .isPresent();
    }

    private MembershipLiveness liveness() {
        return MembershipLiveness.membershipLiveness(Set::of,
                                                     () -> Set.copyOf(tracked),
                                                     live::contains,
                                                     _ -> false,
                                                     Set::of,
                                                     () -> 0,
                                                     _ -> Option.none());
    }

    private ClusterTopologyManager managerOn(NodeId self) {
        var config = new TopologyConfig(self, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(INFO_SELF, INFO_NEXT));
        var snapshotSource = new StubSnapshotSource();
        var observerRouter = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, observerRouter, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT).unwrap();
        var lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(new AccountLifecycle(account), self, kvStore, this::apply, () -> true, () -> 5);
        var created = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    lifecycle,
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshotSource,
                                                                    Option::none,
                                                                    this::apply,
                                                                    () -> ClusterPhase.NORMAL,
                                                                    DrainSink.synchronous(_ -> {}, _ -> {}),
                                                                    _ -> {},
                                                                    Option::none,
                                                                    Option::none,
                                                                    liveness());

        created.setRetirementRefusal(_ -> retirementRefusal.get());
        created.setDrainLedgerReader(drains::get);
        created.setOperatorWarningSink(OperatorWarningSink.handingOffTo(events::add));
        created.activate();

        return created;
    }

    private static InstanceInfo instance(String id, InstanceStatus status) {
        return new InstanceInfo(new InstanceId(id), status, List.of(), InstanceType.ON_DEMAND, Map.of(), Option.none(), Option.none());
    }

    private static EnvironmentError notFound() {
        return EnvironmentError.instanceNotFound(InstanceId.instanceId(MACHINE).unwrap());
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class,
                        _ -> {});

        return router;
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// One provider account with one machine. A terminate makes it disappear at once, or, while `lagging`, leaves it listed.
    private final class Account implements ComputeProvider {
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean lagging = new AtomicBoolean();
        final List<String> terminated = new CopyOnWriteArrayList<>();
        final List<AdmissionState> admissionAtTerminate = new CopyOnWriteArrayList<>();

        @Override
        public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("createFrom").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId instanceId) {
            terminated.add(instanceId.value());
            admissionAtTerminate.add(admission());
            running.set(lagging.get());

            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            return Promise.success(running.get() ? List.of(instance(MACHINE, new InstanceStatus.Running())) : List.of());
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
            return running.get()
                   ? Promise.success(instance(MACHINE, new InstanceStatus.Running()))
                   : notFound().promise();
        }
    }

    private record AccountLifecycle(ComputeProvider account) implements NodeLifecycleManager {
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
            return account.listInstances();
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId, SourceName source, String expectedBinding) {
            return account.listInstances();
        }

        @Override
        public Promise<List<InstanceInfo>> ownInstancesOf(NodeId node, SourceName source, String expectedBinding) {
            return account.listInstances();
        }

        @Override
        public Promise<Unit> terminateInstance(InstanceId instance, SourceName source, String expectedBinding) {
            return account.terminate(instance);
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source, String expectedBinding) {
            return account.instanceStatus(instanceId);
        }

        @Override
        public Result<String> sourceBinding(SourceName source) {
            return Result.success(BINDING);
        }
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
}
