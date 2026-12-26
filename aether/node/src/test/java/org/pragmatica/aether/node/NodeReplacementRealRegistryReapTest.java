// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.testing.ControlledTime;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.TerminationRetirement;
import org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.cluster.NodeLifecycleManager;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner;
import org.pragmatica.aether.deployment.cluster.ReapGivenUp;
import org.pragmatica.aether.deployment.cluster.SourceComputeRegistry;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1543, v-2042: the confirmed reap against the REAL `SourceComputeRegistry`, the REAL `CapacityControlledLifecycle` and the REAL
/// topology manager, with reservations read back from the store. The earlier unit fakes answered every binding, which hid that the
/// registry refuses the bindings an EXTERNAL reservation carries (`""`, `external-uncounted`):
///
/// - an EXTERNAL replacement that is rolled back is confirmed by leaving the membership and its reservation is released, with NO
///   provider call;
/// - a provider-backed source whose listing fails, or lists nothing it ever listed, is never read as gone, and one that lists the
///   instance is terminated and confirmed.
@Timeout(120)
class NodeReplacementRealRegistryReapTest {
    private static final String CONFIG = """
        config_version = "1.0.0"
        [cluster]
        name = "test"
        version = "1.0.0"
        [source.west]
        type = "cloud"
        provider = "hetzner"
        credentials = "west-token"
        region = "west-region"
        [source.west.core]
        count = 3
        instance_type = "small"
        """;
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId OLD = new NodeId("core-old");
    private static final NodeId FRESH = new NodeId("fresh-1");
    private static final LeaderValue LEADER = new LeaderValue(CORE, 1);
    private static final SourceName WEST = SourceName.sourceName("west").unwrap();
    private static final String DRAIN_MARKER = "test-drain";
    private static final long DRAIN_LIMIT_SECONDS = 5;
    /// The first attempt of a reap and its 12 retries.
    private static final int REAP_ATTEMPTS = 13;
    private static final org.pragmatica.lang.io.TimeSpan HELD_COMMIT = timeSpan(10).seconds();

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    });
    private final java.util.List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    /// When set, the hand-off thread holds the `instance-termination-cleared` warning (and those behind it) until this promise resolves. The sink hands every
    /// warning to its own thread, so a warning raised before a call returns may reach `warnings` after it: the gate makes that schedule the one that runs.
    private final AtomicReference<Promise<Unit>> clearedWarningGate = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean lagTerminate = new java.util.concurrent.atomic.AtomicBoolean();
    /// The provider accepts a terminate but its listing never changes: the instance is still listed afterwards.
    private final java.util.concurrent.atomic.AtomicBoolean stuck = new java.util.concurrent.atomic.AtomicBoolean();
    /// When set, a terminate answers with this promise (an attempt in flight) after counting itself.
    private final AtomicReference<Promise<Unit>> terminateGate = new AtomicReference<>();
    /// When set, EVERY KV commit through the manager's writer is held behind this promise and applied in SUBMISSION order when it resolves (a consensus log
    /// ordering the commands of one leader).
    private final AtomicReference<Promise<Unit>> fifoGate = new AtomicReference<>();
    /// The DRAIN commands the managers issued.
    private final java.util.List<NodeId> requestedDrains = new java.util.concurrent.CopyOnWriteArrayList<>();
    /// When set, the NEXT KV commit through the manager's writer is held until this promise resolves (one commit in flight).
    private final AtomicReference<Promise<Unit>> processGate = new AtomicReference<>();
    /// The DRAIN commands the managers cleared.
    private final java.util.List<NodeId> clearedDrains = new java.util.concurrent.CopyOnWriteArrayList<>();
    /// Every KV batch the manager's writer submitted, in submission order (NT-98 / NT-103 read what each retirement submitted).
    private final java.util.List<List<KVCommand<AetherKey>>> submitted = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicInteger lists = new AtomicInteger();
    private final AtomicInteger terminates = new AtomicInteger();
    private final AtomicReference<Promise<List<InstanceInfo>>> listing = new AtomicReference<>(Promise.success(List.of()));
    private final Map<NodeId, String> states = new java.util.concurrent.ConcurrentHashMap<>();
    private final NodeReplacementIndex index = NodeReplacementIndex.nodeReplacementIndex();
    private NodeLifecycleManager lifecycle;
    /// What a manager built from here on asks its drains of.
    private DrainSink drainSink = DrainSink.synchronous(requestedDrains::add, _ -> {});
    private ClusterTopologyManager ctmUnderTest;
    private NodeReplacementWiring.Wiring wiring;
    private String realBinding;
    private NodeLifecycleManager delegateLifecycle;
    private final java.util.List<OperatorWarningSink> sinks = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.List<ClusterTopologyManager> managers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.Semaphore drained = new java.util.concurrent.Semaphore(0);

    /// Retries, re-checks, grace timers and awaits run on this clock; it moves only inside a call of the test.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @BeforeEach
    @SuppressWarnings({"rawtypes", "unchecked"})
    void setUp() {
        var registry = SourceComputeRegistry.sourceComputeRegistry(() -> Option.some(new ClusterConfigValue(Option.some(CONFIG), "test", "1.0.0", List.of(), 3, 9, "test", 1L, 1L)),
                                                                   config -> Result.success(EnvironmentIntegration.withCompute(new CountingProvider())));

        realBinding = registry.binding(WEST).unwrap();
        store.process(store.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LEADER))));
        put(AetherKey.ClusterConfigKey.CURRENT, new ClusterConfigValue(Option.some(CONFIG), "test", "1.0.0", List.of(), 3, 9, "test", 1L, 1L));
        var delegate = NodeLifecycleManager.nodeLifecycleManager(registry, _ -> Result.success(WEST), Option.none(), Option.none());

        delegateLifecycle = delegate;

        lifecycle = CapacityControlledLifecycle.capacityControlledLifecycle(delegate, CORE, store, this::process, () -> true, () -> 10);
        var ctm = ctmOver(lifecycle);

        ctmUnderTest = ctm;
        wiring = replacements(ctm, ClusterTopologyManager.OrderedDrains.NONE, () -> 1_000L);
    }

    /// The replacement wiring over `ctm`: what it reads of the drains, and its clock in milliseconds.
    private NodeReplacementWiring.Wiring replacements(ClusterTopologyManager ctm, ClusterTopologyManager.OrderedDrains orderedDrains, LongSupplier clock) {
        var fsm = mock(MembershipFsm.class);

        when(fsm.memberStates()).thenAnswer(call -> Map.copyOf(states));

        return NodeReplacementWiring.wire(new NodeReplacementWiring.Inputs(CORE,
                                                                           () -> true,
                                                                           store,
                                                                           this::process,
                                                                           index,
                                                                           () -> fsm,
                                                                           Option::none,
                                                                           Option::none,
                                                                           java.util.Set::of,
                                                                           java.util.Set::of,
                                                                           node -> "",
                                                                           ctm,
                                                                           node -> Promise.success(NodeReplacementWiring.DrainOutcome.admitted()),
                                                                           node -> false,
                                                                           orderedDrains,
                                                                           Option::none,
                                                                           node -> false,
                                                                           java.util.Set::of,
                                                                           () -> 10,
                                                                           OperatorWarningSink.logOnly(),
                                                                           clock,
                                                                           NodeReplacementPlanner.Timings.parse("60000,60000,60000,60000,0,60000,60000")));
    }

    /// The managers' timers are stopped while time is still held.
    @AfterEach
    void tearDown() {
        managers.forEach(ClusterTopologyManager::deactivate);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private Promise<List<Object>> process(List<KVCommand<AetherKey>> commands) {
        submitted.add(commands);

        var fifo = fifoGate.get();

        if (fifo != null) {
            return fifo.flatMap(_ -> Promise.success(store.process(store.createBatch(commands))));
        }

        var gate = processGate.getAndSet(null);

        if (gate == null) {
            var applied = store.process(store.createBatch(commands));
            var hook = afterProcessHook.getAndSet(null);

            if (hook != null) {
                hook.run();
            }

            if (deletesAMark(commands)) {
                var afterDelete = afterMarkDeleteHook.getAndSet(null);

                if (afterDelete != null) {
                    afterDelete.run();
                }
            }

            return Promise.success(applied);
        }

        return gate.flatMap(_ -> Promise.success(store.process(store.createBatch(commands))));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void put(AetherKey key, AetherValue value) {
        store.process(store.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                java.util.UUID.randomUUID().toString(),
                                                                                LEADER,
                                                                                List.of(),
                                                                                List.of(new KVCommand.Mutation<>(key, Option.none(), Option.some(value)))))));
    }

    private ClusterTopologyManager ctmOver(NodeLifecycleManager lifecycleManager) {
        return newManager(lifecycleManager, false);
    }

    /// A real topology manager over the real lifecycle. `replayCapable` gives it a committed cluster name and a quorum-safe view, as a node that has
    /// just become leader has, so that its activation replay reads the provider.
    private ClusterTopologyManager newManager(NodeLifecycleManager lifecycleManager, boolean replayCapable) {
        return newManager(lifecycleManager, replayCapable, 60L, warnings);
    }

    /// `provisioningMillis` sizes every interval the manager derives (retry: a sixth, re-check: five, replay grace: one); `into` receives the
    /// operator events this manager raises, so that two managers (a leader and its successor) can be told apart.
    private ClusterTopologyManager newManager(NodeLifecycleManager lifecycleManager,
                                              boolean replayCapable,
                                              long provisioningMillis,
                                              java.util.List<String> into) {
        var snapshotSource = new GenerationSnapshotSource() {
            @Override public Option<MembershipView> currentMembershipView() { return Option.none(); }
            @Override public long observedRabiaTerm() { return 0L; }
        };
        var self = NodeInfo.nodeInfo(CORE, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(CORE, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config, router, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var ctm = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                lifecycleManager,
                                                                AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(provisioningMillis).millis()),
                                                                DeploymentMap.deploymentMap(),
                                                                snapshotSource,
                                                                () -> replayCapable
                                                                      ? Option.some(new ClusterConfigValue(Option.some(CONFIG), "test", "1.0.0", List.of(), 3, 9, "test", 1L, 1L))
                                                                      : Option.<ClusterConfigValue> none(),
                                                                commands -> Promise.success(List.<Object> of()),
                                                                () -> AetherValue.ClusterPhase.NORMAL,
                                                                drainSink,
                                                                clearedDrains::add,
                                                                Option::none,
                                                                MembershipLiveness.membershipLiveness(() -> replayCapable ? Set.of(CORE, new NodeId("c-2"), new NodeId("c-3")) : Set.of(),
                                                                                                      Set::of,
                                                                                                      node -> Option.option(states.get(node)).filter(state -> !"Dead".equals(state)).isPresent(),
                                                                                                      _ -> false,
                                                                                                      Set::of,
                                                                                                      () -> 3,
                                                                                                      _ -> Option.none()));

        var sink = OperatorWarningSink.handingOffTo(warning -> publish(into, warning));

        sinks.add(sink);
        managers.add(ctm);
        ctm.setOperatorWarningSink(sink);
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.setNodeReplacements(index);
        ctm.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.hierarchyStateWriter(() -> store.getTyped(LeaderKey.INSTANCE, LeaderValue.class),
                                                                                                                       key -> store.get(key),
                                                                                                                       this::process));
        ctm.setUnconfirmedMarks(() -> {
            var marks = new java.util.HashMap<NodeId, AetherValue.UnconfirmedTerminationValue>();

            store.forEach(AetherKey.UnconfirmedTerminationKey.class, AetherValue.UnconfirmedTerminationValue.class, (key, mark) -> marks.put(key.nodeId(), mark));

            return Map.copyOf(marks);
        });
        ctm.activate();

        return ctm;
    }

    private void publish(java.util.List<String> into, org.pragmatica.utility.warning.OperatorWarning warning) {
        if (DRAIN_MARKER.equals(warning.subject())) {
            drained.release();

            return;
        }

        if (warning.code() == org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_CLEARED && clearedWarningGate.get() != null) {
            clearedWarningGate.get().await();
        }

        into.add(warning.code().code() + ":" + warning.subject() + ":" + warning.message());
    }

    private void record(NodeReplacementValue record) {
        put(new AetherKey.NodeReplacementKey(OLD), record);
        index.put(new AetherKey.NodeReplacementKey(OLD), record);
    }

    private Option<CapacityReservationValue> reservation(NodeId node) {
        return store.getTyped(new AetherKey.CapacityReservationKey(node), CapacityReservationValue.class);
    }

    private Option<NodeReplacementValue> committed() {
        return store.getTyped(new AetherKey.NodeReplacementKey(OLD), NodeReplacementValue.class);
    }

    private static InstanceInfo instance(NodeId node, String id, InstanceStatus status) {
        return new InstanceInfo(InstanceId.instanceId(id).unwrap(), status, List.of(), InstanceType.ON_DEMAND, Map.of("aether.node-id", node.id()), Option.some(node.id()), Option.none());
    }

    /// An EXTERNAL replacement rolled back before its node arrived reaches ROLLED_BACK and returns its slot, and no provider call is
    /// made: the registry would refuse the reservation's binding and a listing of the operator's own node proves nothing.
    @Test
    void anExternalRollback_reachesRolledBack_andReleasesTheSlot_withoutAProviderCall() {
        put(new AetherKey.CapacityReservationKey(FRESH), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.DISPATCHED));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.JOINING, 1L, "west", "", NodeReplacementValue.MODE_EXTERNAL, 0, "", 1L));

        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).as("the rollback is committed").isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(reservation(FRESH).isEmpty()).as("and the reservation is returned with the reap, before the commit").isTrue();
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(4);
        assertThat(lists.get() + terminates.get()).as("no provider list or terminate call for an EXTERNAL node").isZero();

        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).as("the slot is returned once").isEqualTo(4);
        assertThat(reservation(FRESH).isEmpty()).isTrue();
    }

    /// An external replacement whose node is still a member is not confirmed gone: nothing is committed until it leaves.
    @Test
    void anExternalRollback_waitsForTheNodeToLeaveTheMembership() {
        put(new AetherKey.CapacityReservationKey(FRESH), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.DISPATCHED));
        states.put(FRESH, "Member");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.JOINING, 1L, "west", "", NodeReplacementValue.MODE_EXTERNAL, 0, "", 1L));

        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).as("still JOINING: the node has not left").isEqualTo(NodeReplacementPhase.JOINING);
        states.remove(FRESH);
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
    }

    /// An EXTERNAL-joined node being retired (its reservation OBSERVED, binding "") is confirmed by leaving the membership, its
    /// reservation is released and its slot returned once, again with no provider call: it could never be reaped through the registry.
    @Test
    void aRetiredExternalJoinedNode_isConfirmedByDeparture_andItsReservationIsReleased() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Dead");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));

        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(reservation(OLD).isEmpty()).as("returned with the reap").isTrue();
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(4);
        assertThat(lists.get() + terminates.get()).as("no provider call").isZero();

        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(4);
    }

    /// Ledger-less cluster: the reservation carries the uncounted marker, which the registry refuses just as it refuses `""`. A rolled-back
    /// EXTERNAL replacement reaches ROLLED_BACK without a provider call and the never-counted reservation is dropped (not released: a
    /// release would hand back a slot nobody took).
    @Test
    void anUncountedExternalRollback_isConfirmedByDeparture_andTheReservationIsDropped_withoutAProviderCall() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(FRESH), new CapacityReservationValue("west", NodeReplacementWiring.UNCOUNTED, "core", CapacityReservationPhase.DISPATCHED));
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.JOINING, 1L, "west", "", NodeReplacementValue.MODE_EXTERNAL, 0, "", 1L));

        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(reservation(FRESH).isEmpty()).as("dropped in the same transaction").isTrue();
        assertThat(lists.get() + terminates.get()).as("no provider call").isZero();

        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).as("nothing was taken, nothing is returned").isEqualTo(4);
    }

    /// The retiring variant: an EXTERNAL-joined old node on an uncounted reservation is confirmed by departure and its reservation dropped; the
    /// ledger is untouched (a RELEASED marker would make the lifecycle decrement a slot that was never counted).
    @Test
    void aRetiredUncountedExternalNode_hasItsReservationDropped_andTheLedgerIsUntouched() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", NodeReplacementWiring.UNCOUNTED, "core", CapacityReservationPhase.DISPATCHED));
        states.put(OLD, "Dead");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));

        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(reservation(OLD).isEmpty()).as("dropped, not marked released").isTrue();
        assertThat(lists.get() + terminates.get()).as("no provider call").isZero();

        lifecycle.reconcileRefusals().await().unwrap();

        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(4);
    }

    /// R4 (negative): a replacement the CTM dispatched but the provider has NEVER listed, followed by one empty listing, is not rolled back:
    /// an empty listing proves nothing about an instance that may simply not have appeared yet.
    @Test
    void aDispatchedReplacementNeverListed_isNotRolledBack_onOneEmptyListing() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(FRESH), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.DISPATCHED));
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.PROVISIONING, 1L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        listing.set(Promise.success(List.of()));

        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).as("still PROVISIONING: nothing confirms the dispatched instance is gone").isEqualTo(NodeReplacementPhase.PROVISIONING);
        assertThat(lists.get()).as("the provider WAS asked").isPositive();
        assertThat(terminates.get()).isZero();
    }

    /// R5: the drain backstop's reap of an EXTERNAL node (reservation without a provider binding) is a quiet success, with no provider
    /// call and no refusal; a provider-bound node is still terminated through the provider.
    @Test
    void terminatingAnExternalNode_makesNoProviderCall_andARefusalIsNotRaised() {
        put(new AetherKey.CapacityReservationKey(FRESH), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));

        assertThat(lifecycle.terminateNode(FRESH).await().isSuccess()).as("external: nothing to terminate, no refusal").isTrue();
        assertThat(lifecycle.terminateNode(FRESH, WEST).await().isSuccess()).isTrue();
        assertThat(lists.get() + terminates.get()).as("no provider call for the external node").isZero();

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        assertThat(lifecycle.terminateNode(OLD).await().isSuccess()).as("control: a provider-bound node is terminated").isTrue();
        assertThat(terminates.get()).isEqualTo(1);
    }

    /// A provider-backed source (real binding): a failed listing is not gone, an empty listing of an instance never listed is not gone,
    /// and an instance that is listed is terminated and confirmed; only then DONE.
    @Test
    void aProviderSource_isDoneOnlyAfterAListedInstanceIsTerminated_neverOnAFailedOrAnUnattributedListing() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Dead");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).as("a failed listing is not 'gone'").isEqualTo(NodeReplacementPhase.RETIRING_OLD);
        assertThat(lists.get()).as("the real registry accepted the real binding and the provider WAS asked").isPositive();

        listing.set(Promise.success(List.of()));
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).as("an empty listing of an instance never listed is not 'gone'").isEqualTo(NodeReplacementPhase.RETIRING_OLD);
        assertThat(terminates.get()).isZero();

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(terminates.get()).as("a listed instance is terminated").isEqualTo(1);
        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.DONE);
    }

    /// Ruling e9959fa6d(2) for the replacement wiring's own memory: the confirmation of a reap describes one incarnation of the id. The id is up again
    /// (a node restarted under it) and retired by a later replacement: its new instance is terminated, not skipped as "already reaped".
    @Test
    void aNodeSeenUpAgain_isReapedAgainByALaterReplacement_notSkippedAsAlreadyReaped() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Dead");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();
        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(terminates.get()).isEqualTo(1);

        // The id is up again, with a new instance and a new reservation, and a later replacement retires it.
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Member");
        joins(OLD);
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        var later = new NodeReplacementValue(new NodeId("fresh-2"), "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 2L);

        replaceRecord(later);
        wiring.reconciler().reconcile().await();
        states.put(OLD, "Dead");
        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(terminates.get()).as("the second incarnation's instance is terminated, not skipped as already reaped").isEqualTo(2);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void replaceRecord(NodeReplacementValue next) {
        var key = new AetherKey.NodeReplacementKey(OLD);
        var existing = store.getTyped(key, NodeReplacementValue.class);

        store.process(store.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                java.util.UUID.randomUUID().toString(),
                                                                                LEADER,
                                                                                List.of(),
                                                                                List.of(new KVCommand.Mutation<>(key, existing.map(v -> (AetherValue) v), Option.some((AetherValue) next)))))));
        index.put(key, next);
    }

    // ---- #4761: the gate at the provider call -----------------------------------------------------------------------------

    /// A worker scale-down deletes through the lifecycle directly, past the topology manager: the call is the one its actuator makes. An
    /// operator's drain of the same worker is running.
    @Test
    void aWorkerScaleDown_doesNotDeleteANodeWhoseDrainRuns_andDeletesItOnceTheDrainEnded() {
        var worker = new NodeId("worker-1");
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var settled = new AtomicBoolean();

        ctmUnderTest.setOrderedDrains(TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry,
                                                                                                    _ -> settled.get(),
                                                                                                    Set::of,
                                                                                                    _ -> true,
                                                                                                    () -> MembershipFsm.MIN_DRAIN_WINDOW));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(worker), new CapacityReservationValue("west", realBinding, "worker", CapacityReservationPhase.OBSERVED));
        listing.set(Promise.success(List.of(instance(worker, "i-w", InstanceStatus.RUNNING))));
        registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(worker, DrainCommandRegistry.Requester.OPERATOR, 0L, 0L)), 1L);

        lifecycle.terminateNode(worker, WEST).await();
        assertThat(terminates.get()).as("the drain runs").isZero();

        settled.set(true);
        lifecycle.terminateNode(worker, WEST).await();
        assertThat(terminates.get()).as("the drain ended").isEqualTo(1);
    }

    /// A hold of the gate is "not yet", never a failure: it outlasts the retries a failing reap has, marks nothing and warns nobody. The manager
    /// is told of no drain, so that only the gate at the provider call holds the reap.
    @Test
    void aReapHeldAtTheProviderCall_spendsNoRetry_andDeletesOnceTheDrainEnded() {
        var mayStillRun = new AtomicBoolean(true);
        var asked = new AtomicInteger();

        lifecycle.setOrderedDrains(drains(_ -> asked.incrementAndGet() > 0 && mayStillRun.get(), _ -> {}));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);

        time.until(() -> asked.get() > 2 * REAP_ATTEMPTS, timeSpan(1).hours());
        assertThat(terminates.get()).as("held").isZero();
        assertThat(warnings()).as("no operator event for a hold").isEmpty();

        mayStillRun.set(false);
        time.until(() -> terminates.get() == 1, timeSpan(1).hours());
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("and confirmed").isTrue());
    }

    /// The registry keeps the time of an order that is still pinned, so the time is dropped only after the pending drain is cleared.
    @Test
    void aNodeThatJoinsAgain_hasItsPendingDrainCleared_beforeItsOrderIsForgotten() {
        var clearedAtForget = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();

        ctmUnderTest.setOrderedDrains(drains(_ -> false, node -> clearedAtForget.add(clearedDrains.contains(node))));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        retire(OLD);
        assertThat(clearedDrains).as("control: the drain is pending").isEmpty();

        joins(OLD);

        assertThat(clearedAtForget).containsExactly(true);
    }

    // ---- #4761: a replacement deletes through the same gate ---------------------------------------------------------------

    /// The bound of a replaced node counts from the command: 12 s in the queue, then the member is held Dead 15 s after the order, 3 s into its
    /// drain, and its command is dropped.
    @Test
    void aReplacedNode_isNotDeleted_beforeTheBoundFromItsCommand_howeverLongItWasQueued() {
        var now = new AtomicLong(1_000L);
        var registry = registryAt(now);
        var queued = new AtomicReference<>(Set.of(OLD));
        var replacements = gatedReplacements(ctmUnderTest, registry, _ -> false, queued::get, now);

        hosted(OLD);
        states.put(OLD, "Departing");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.DRAINING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        passes(replacements);

        now.addAndGet(12_000L);
        registry.projectExactly(Option.some(commandOf(OLD)), 1L);
        passes(replacements);

        now.addAndGet(3_000L);
        states.put(OLD, "Dead");
        queued.set(Set.of());
        registry.projectExactly(Option.none(), 1L);
        passes(replacements);

        var listedBefore = lists.get();

        now.addAndGet(MembershipFsm.MIN_DRAIN_WINDOW.millis() - 3_001L);
        passes(replacements);
        assertThat(terminates.get()).as("the drain may still run").isZero();
        assertThat(lists.get()).as("a held node costs no provider listing").isEqualTo(listedBefore);

        now.addAndGet(1L);
        passes(replacements);
        assertThat(terminates.get()).as("the bound from the command is over").isEqualTo(1);
    }

    /// am8: the old node waits more than 300 s behind other drains, five times the retiring budget of this harness. The wait never ends the
    /// replacement: the node is drained, then deleted.
    @Test
    void aReplacedNodeQueuedLongerThanTheRetiringBudget_isDrainedThenDeleted_neverKeptBoth() {
        var now = new AtomicLong(1_000L);
        var settled = new AtomicBoolean();
        var registry = registryAt(now);
        var queued = new AtomicReference<>(Set.of(OLD));
        var replacements = gatedReplacements(ctmUnderTest, registry, _ -> settled.get(), queued::get, now);

        hosted(OLD);
        states.put(OLD, "Departing");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 61_000L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        for (int i = 0; i < 31; i++) {
            passes(replacements);
            now.addAndGet(10_000L);
        }

        assertThat(committed().unwrap().phase()).as("queued for 310 s").isEqualTo(NodeReplacementPhase.RETIRING_OLD);
        assertThat(terminates.get()).as("not drained yet").isZero();

        registry.projectExactly(Option.some(commandOf(OLD)), 1L);
        queued.set(Set.of());
        passes(replacements);
        assertThat(terminates.get()).as("its drain runs").isZero();

        now.addAndGet(3_000L);
        settled.set(true);
        states.put(OLD, "Dead");
        passes(replacements);
        assertThat(terminates.get()).as("deleted once drained").isEqualTo(1);
        assertThat(committed().unwrap().phase()).isNotEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
    }

    /// An old node that is up in RETIRING_OLD with no drain under way (it came back) is drained by the retirement itself, never deleted undrained.
    @Test
    void anUndrainedOldNodeThatIsStillUp_isDrainedByItsRetirement_beforeItIsDeleted() {
        var now = new AtomicLong(1_000L);
        var settled = new AtomicBoolean();
        var replacements = gatedReplacements(ctmUnderTest, registryAt(now), _ -> settled.get(), () -> Set.copyOf(requestedDrains), now);

        hosted(OLD);
        states.put(OLD, "Member");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        passes(replacements);
        assertThat(requestedDrains).containsExactly(OLD);
        assertThat(terminates.get()).as("ordered to drain, not deleted").isZero();

        settled.set(true);
        passes(replacements);
        assertThat(terminates.get()).as("the drain ended").isEqualTo(1);
    }

    /// A replacement that hosts work is drained before the rollback deletes it. Its wait in the queue is longer than the 60 s the rollback has
    /// for a deletion that fails: a hold is "not yet" and spends none of them.
    @Test
    void aRolledBackReplacement_isNotDeleted_beforeItsDrainEnded_andTheHoldSpendsNoBudget() {
        var now = new AtomicLong(1_000L);
        var registry = registryAt(now);
        var replacements = gatedReplacements(ctmUnderTest, registry, _ -> false, () -> Set.copyOf(requestedDrains), now);

        hosted(FRESH);
        states.put(FRESH, "Member");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.JOINING, 1L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        passes(replacements);
        assertThat(requestedDrains).as("control: the rollback orders the drain").containsExactly(FRESH);

        now.addAndGet(61_000L);
        passes(replacements);
        assertThat(committed().unwrap().phase()).as("queued past the budget").isEqualTo(NodeReplacementPhase.JOINING);

        registry.projectExactly(Option.some(commandOf(FRESH)), 1L);
        now.addAndGet(MembershipFsm.MIN_DRAIN_WINDOW.millis() - 1L);
        passes(replacements);
        assertThat(terminates.get()).as("the drain may still run").isZero();

        now.addAndGet(1L);
        passes(replacements);
        assertThat(terminates.get()).as("the bound from the command is over").isEqualTo(1);
        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
    }

    /// A replacement that never connected has no boot token, so the ledger takes no drain for it: there is nothing to drain.
    @Test
    void aRolledBackReplacementThatNeverBecameAMember_isDeletedAtOnce() {
        var now = new AtomicLong(1_000L);

        drainSink = DrainSink.acknowledging((node, _) -> new DrainLedgerWriter.Failure.NoBootToken(node, "no boot token").promise(), _ -> {});
        var replacements = gatedReplacements(ctmOver(lifecycle), registryAt(now), _ -> false, Set::of, now);

        hosted(FRESH);
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.JOINING, 1L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        passes(replacements);

        assertThat(terminates.get()).isEqualTo(1);
        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
    }

    /// In the leader's term 1, the term the tests project in. Outside a term every first sight counts as now, so no bound would end.
    private static DrainCommandRegistry registryAt(AtomicLong nowMs) {
        var registry = DrainCommandRegistry.drainCommandRegistry(() -> nowMs.get() * 1_000_000L);

        registry.bindTerm(() -> 1L);

        return registry;
    }

    private static DrainCommandRegistry.Head commandOf(NodeId node) {
        return DrainCommandRegistry.Head.head(node, DrainCommandRegistry.Requester.OPERATOR, 0L, 0L);
    }

    /// `ctm` and the replacements over it, with the production rule for a drain that may still run.
    private NodeReplacementWiring.Wiring gatedReplacements(ClusterTopologyManager ctm,
                                                           DrainCommandRegistry registry,
                                                           Predicate<NodeId> settled,
                                                           Supplier<Set<NodeId>> queued,
                                                           AtomicLong nowMs) {
        var gate = TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry, settled, queued, node -> !"Dead".equals(states.get(node)), () -> MembershipFsm.MIN_DRAIN_WINDOW);

        ctm.setOrderedDrains(gate);

        return replacements(ctm, gate, nowMs::get);
    }

    /// The node's machine runs at the provider and holds a counted slot.
    private void hosted(NodeId node) {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(node), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        listing.set(Promise.success(List.of(instance(node, "i-1", InstanceStatus.RUNNING))));
    }

    /// Two passes, each on the record that is committed by then.
    private void passes(NodeReplacementWiring.Wiring replacements) {
        for (int i = 0; i < 2; i++) {
            replacements.reconciler().reconcile().await();
            index.put(new AetherKey.NodeReplacementKey(OLD), committed().unwrap());
        }
    }

    private static ClusterTopologyManager.OrderedDrains drains(Predicate<NodeId> mayStillRun, Consumer<NodeId> forget) {
        return new ClusterTopologyManager.OrderedDrains() {
            @Override
            public boolean mayStillRun(NodeId node) {
                return mayStillRun.test(node);
            }

            @Override
            public void forget(NodeId node) {
                forget.accept(node);
            }

            @Override
            public void leftUnfinished(NodeId node) {}
        };
    }

    // ---- #2062: every retirement reap is a confirmed reap -----------------------------------------------------------------

    private void retire(NodeId node) {
        ctmUnderTest.drainNode(node, org.pragmatica.aether.deployment.cluster.DrainReason.OPERATOR_COMMAND).await();
    }

    /// Scale-down / operator drain of a bootstrap node that was never listed and has no reservation: the reap lists it (committing the
    /// observed reservation), terminates it at the provider and confirms by a second listing. Before the fix this was "Cannot terminate
    /// without a committed capacity source binding", logged and dropped.
    @Test
    void aBootstrapNodeWithNoReservation_isTerminatedAndConfirmed_whenItIsRetired() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        retire(OLD);

        within(10, () -> assertThat(terminates.get()).as("terminated at the provider").isEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("the listing committed the reservation, the confirmed termination released it").isTrue());
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).as("observed (+1) then released (-1)").isEqualTo(3);
        assertThat(lists.get()).as("listed before and after the terminate").isGreaterThanOrEqualTo(2);
        assertThat(warnings()).as("confirmed: no operator event").isEmpty();
    }

    /// A listing error is retried, never read as "gone": the node is terminated once the provider answers.
    @Test
    void aListingErrorOnRetirement_isRetried_notReadAsGone() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        retire(OLD);
        time.until(() -> lists.get() >= 2, timeSpan(10).seconds());

        assertThat(terminates.get()).as("nothing terminated while the listing fails").isZero();

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        within(10, () -> assertThat(terminates.get()).as("retried and terminated").isEqualTo(1));
    }

    /// After the bounded retries an operator event names the node and the cause, and its recovery follows a later confirmation.
    @Test
    void aReapThatCannotBeConfirmed_endsInAnOperatorEventNamingTheNode_andRecovers() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        retire(OLD);

        within(20, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("provider API down")));
        assertThat(terminates.get()).isZero();

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);

        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-confirmed:" + OLD.id())));
    }

    // ---- phase-3 design 12 item 4b: the termination authorities retire the directive and the departure record together (B18, B19) ----

    private static final AetherValue.NodeDepartureValue DEPARTED = new AetherValue.NodeDepartureValue(AetherValue.DepartureState.DEPARTED,
                                                                                                      1L,
                                                                                                      new AetherValue.ProcessIncarnation(1L, 7L),
                                                                                                      Option.some(AetherValue.DepartureCause.NODE_REMOVED),
                                                                                                      1L);

    private void identityOf(NodeId node) {
        put(AetherKey.ActivationDirectiveKey.activationDirectiveKey(node), AetherValue.ActivationDirectiveValue.core());
        put(new AetherKey.NodeDepartureKey(node), DEPARTED);
    }

    private boolean holds(AetherKey key) {
        return store.get(key).isPresent();
    }

    /// B18 under the FSM2 binding. Red when: a confirmed reap leaves the directive or the departure record, or removes one without the other.
    @Test
    void aConfirmedReap_retiresTheDirectiveAndTheDepartureRecordTogether_underTheFsm2Binding() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        identityOf(OLD);
        ctmUnderTest.setTerminationRetirements(TerminationRetirement.production(store, this::process, () -> false, org.pragmatica.utility.warning.OperatorWarningSink.logOnly()),
                                               TerminationRetirement.NONE);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        retire(OLD);

        within(10, () -> assertThat(List.of(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD)), holds(new AetherKey.NodeDepartureKey(OLD))))
                                         .as("directive and record leave together").containsExactly(false, false));
    }

    /// B18 under the LEGACY binding (NONE): the confirmed reap leaves both, as LEGACY deletes the directive at NodeRemoved instead.
    @Test
    void aConfirmedReap_retiresNothing_underTheLegacyBinding() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        identityOf(OLD);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        retire(OLD);

        within(10, () -> assertThat(terminates.get()).isEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("confirmed").isTrue());
        assertThat(List.of(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD)), holds(new AetherKey.NodeDepartureKey(OLD)))).containsExactly(true, true);
    }

    private void unconfirmedReapOf(NodeId node) {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        identityOf(node);
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        retire(node);
        within(20, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + node.id())));
    }

    /// B19 under the FSM2 binding. Red when: an operator --force clear leaves the directive or the departure record, or removes one without the
    /// other.
    @Test
    void aForcedClear_retiresTheDirectiveAndTheDepartureRecordTogether_underTheFsm2Binding() {
        unconfirmedReapOf(OLD);
        ctmUnderTest.setTerminationRetirements(TerminationRetirement.NONE,
                                               TerminationRetirement.production(store, this::process, () -> false, org.pragmatica.utility.warning.OperatorWarningSink.logOnly()));

        ctmUnderTest.clearUnconfirmed(OLD, "operator", "unknown", true).await().onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));

        within(10, () -> assertThat(List.of(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD)), holds(new AetherKey.NodeDepartureKey(OLD))))
                                         .as("directive and record leave together").containsExactly(false, false));
    }

    private static final TerminationRetirement NO_RETIREMENT = TerminationRetirement.NONE;

    private TerminationRetirement production() {
        return TerminationRetirement.production(store, this::process, () -> false, org.pragmatica.utility.warning.OperatorWarningSink.logOnly());
    }

    /// The batches submitted that remove the node's directive or departure record, as the mutated key sets.
    private List<Set<AetherKey>> retirementBatches(NodeId node) {
        var identity = Set.<AetherKey>of(AetherKey.ActivationDirectiveKey.activationDirectiveKey(node), new AetherKey.NodeDepartureKey(node));

        return submitted.stream()
                        .flatMap(List::stream)
                        .filter(KVCommand.LeaderTransaction.class::isInstance)
                        .map(command -> (KVCommand.LeaderTransaction<?, ?>) command)
                        .map(tx -> tx.mutations().stream().map(m -> (AetherKey) m.key()).collect(java.util.stream.Collectors.toSet()))
                        .filter(keys -> keys.stream().anyMatch(identity::contains))
                        .toList();
    }

    private void assertIdentityKept(String why) {
        assertThat(List.of(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD)), holds(new AetherKey.NodeDepartureKey(OLD))))
                .as(why).containsExactly(true, true);
        assertThat(retirementBatches(OLD)).as("no retirement was submitted: " + why).isEmpty();
    }

    /// NT-98 (Q1b), arm 1: the reaper deletes the directive on `confirmedGone`, and the delete and the tombstone (departure record) are one
    /// transaction. Red when: the two keys go in different transactions, or in more than one batch.
    @Test
    void nt98_aConfirmedReap_removesTheDirectiveAndTheRecordInOneLeaderTransaction() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        identityOf(OLD);
        ctmUnderTest.setTerminationRetirements(production(), NO_RETIREMENT);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        retire(OLD);

        within(10, () -> assertThat(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD))).isFalse());
        assertThat(retirementBatches(OLD)).as("exactly one transaction, carrying both keys")
                .containsExactly(Set.of(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD), new AetherKey.NodeDepartureKey(OLD)));
    }

    /// NT-98, arm 2: `notConfirmed` (the listing fails, the instance is not shown gone) keeps the directive and the record. Red when: an
    /// unconfirmed reap retires the identity.
    @Test
    void nt98_aReapThatIsNotConfirmed_keepsTheDirectiveAndTheRecord() {
        unconfirmedReapOf(OLD);
        ctmUnderTest.setTerminationRetirements(production(), NO_RETIREMENT);

        assertIdentityKept("unconfirmed reap");
    }

    /// NT-103 (C3), arm 1: the force-clear retires the directive and the record in one transaction of its own, and the cleared event carries
    /// the operator, the attested instance and the forced flag. Red when: the pair is split or batched with other work, or a field is missing.
    @Test
    void nt103_aForcedClear_retiresTheIdentityInOneTransaction_andTheEventCarriesItsFields() {
        unconfirmedReapOf(OLD);
        ctmUnderTest.setTerminationRetirements(NO_RETIREMENT, production());
        var gate = Promise.<Unit> promise();
        clearedWarningGate.set(gate);

        ctmUnderTest.clearUnconfirmed(OLD, "operator-x", "i-attested", true).await().onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        gate.succeed(Unit.unit());

        within(10, () -> assertThat(holds(new AetherKey.NodeDepartureKey(OLD))).as("the record is GC'd").isFalse());
        assertThat(retirementBatches(OLD)).containsExactly(Set.of(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD), new AetherKey.NodeDepartureKey(OLD)));
        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-cleared:" + OLD.id())
                                                              && w.contains("operator-x") && w.contains("i-attested") && w.contains("forced=true")));
    }

    /// NT-103, arm 2: a node that shows life is never force-cleared; its directive and record stay. Red when: a live node's identity is retired.
    @Test
    void nt103_aForcedClear_ofALiveNode_isRefused_andKeepsTheIdentity() {
        unconfirmedReapOf(OLD);
        ctmUnderTest.setTerminationRetirements(NO_RETIREMENT, production());
        states.put(OLD, "Member");

        var result = ctmUnderTest.clearUnconfirmed(OLD, "operator", "unknown", true).await();

        assertThat(result.isFailure()).as("a live node is not cleared").isTrue();
        assertIdentityKept("live node");
    }

    /// NT-103, arm 3: a clear without force never retires the identity (here it is refused: the provider cannot be asked). Red when: any
    /// non-force path deletes the directive or the record.
    @Test
    void nt103_aClearWithoutForce_neverRetiresTheIdentity() {
        unconfirmedReapOf(OLD);
        ctmUnderTest.setTerminationRetirements(production(), production());

        var result = ctmUnderTest.clearUnconfirmed(OLD, "operator", "unknown", false).await();

        assertThat(result.isFailure()).as("refused without force while the provider cannot answer").isTrue();
        assertIdentityKept("clear without force");
    }

    /// B19 under the LEGACY binding: the forced clear leaves both. The cleared warning reaches `warnings` through the sink's hand-off thread, after the
    /// clear returned (#2749): the gate holds it there, so the test reads it only once it is released. Red when: the warning is read without waiting for the hand-off.
    @Test
    void aForcedClear_retiresNothing_underTheLegacyBinding() {
        unconfirmedReapOf(OLD);
        var gate = Promise.<Unit> promise();
        clearedWarningGate.set(gate);

        ctmUnderTest.clearUnconfirmed(OLD, "operator", "unknown", true).await().onFailure(cause -> org.junit.jupiter.api.Assertions.fail(cause.message()));
        gate.succeed(Unit.unit());

        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-cleared:" + OLD.id())));
        assertThat(List.of(holds(AetherKey.ActivationDirectiveKey.activationDirectiveKey(OLD)), holds(new AetherKey.NodeDepartureKey(OLD)))).containsExactly(true, true);
    }

    /// An EXTERNAL node (operator-started) retired through the same path makes no provider call; its reservation is returned.
    @Test
    void anExternalNodeRetiredThroughTheSharedReap_makesNoProviderCall_andReturnsItsCapacity() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));

        retire(OLD);

        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(4);
        assertThat(lists.get() + terminates.get()).as("no provider call").isZero();
    }

    /// The reservation is released by the confirming listing INSIDE the reap chain; the chain then lists once more and records the confirmation. A count taken at
    /// the release is a count taken mid-chain. The grace handler clears the DRAIN command only after the chain returned.
    private void reapChainHasEnded() {
        within(10, () -> assertThat(clearedDrains).as("the reap chain has ended").contains(OLD));
    }

    /// Moves from timer to timer until `assertion` passes, for at most `seconds` of protocol time.
    private void within(int seconds, Runnable assertion) {
        try {
            time.until(() -> passes(assertion), timeSpan(seconds).seconds());
        } catch (AssertionError notReached) {
            assertion.run();

            throw notReached;
        }
    }

    private boolean passes(Runnable assertion) {
        drainWarnings();

        try {
            assertion.run();

            return true;
        } catch (AssertionError _) {
            return false;
        }
    }

    private java.util.List<String> warnings() {
        drainWarnings();

        return warnings;
    }

    /// The hand-off thread is not counted by the controlled clock, so every sink gets a marker behind the events handed over so far, and the
    /// marker is awaited in real time. A hand-off held by [#clearedWarningGate] cannot drain.
    private void drainWarnings() {
        var gate = clearedWarningGate.get();

        if (gate != null && !gate.isResolved()) {
            return;
        }

        var marker = org.pragmatica.utility.warning.OperatorWarning.operatorWarning(org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_CLEARED,
                                                                                    DRAIN_MARKER,
                                                                                    DRAIN_MARKER);

        sinks.forEach(sink -> sink.accept(marker));

        try {
            assertThat(drained.tryAcquire(sinks.size(), DRAIN_LIMIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)).as("the event hand-off drained")
                                                                                                                 .isTrue();
        } catch (InterruptedException interrupted) {
            throw new AssertionError("interrupted while the event hand-off drained", interrupted);
        }
    }

    private boolean raised(String code) {
        return warnings().stream().anyMatch(w -> w.startsWith(code + ":" + OLD.id()));
    }

    private void joins(NodeId node) {
        ctmUnderTest.onMembershipDecision(MembershipDecision.nodeJoined(node, List.of(CORE, node)));
    }

    /// B1 (v-2062), per INCARNATION (v-2068 F2): NodeRemoved and the drain-grace backstop both reap a drained node. The second finds the instance
    /// already gone and is not re-asked: no provider call, and no "may still be running" event. The same id joining again is a new incarnation
    /// (a bootstrap index re-minted, a harness restarting a node under its id): its RUNNING instance is terminated and its reservation released.
    @Test
    void aSecondReapOfTheSameIncarnation_isNotReAsked_butARejoinedIdIsReapedAgain() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        reapChainHasEnded();
        var calls = lists.get() + terminates.get();

        retire(OLD);
        advance(1500);

        assertThat(lists.get() + terminates.get()).as("the same incarnation is not re-asked").isEqualTo(calls);
        assertThat(warnings()).as("confirmed once, never reported unconfirmed").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));

        joins(OLD);
        states.put(OLD, "Dead");
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        retire(OLD);

        within(10, () -> assertThat(terminates.get()).as("the second incarnation's instance is terminated").isEqualTo(2));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("and its reservation released").isTrue());
        assertThat(warnings()).noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
    }

    /// v-2068 N2, which fails at 4e68c278d: the same id, a second RUNNING instance, after the node joined again.
    @Test
    void aReusedNodeIdsRunningInstance_isTerminatedOnItsSecondRetirement_afterItJoinedAgain() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);
        within(10, () -> assertThat(terminates.get()).isEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());

        joins(OLD);
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        retire(OLD);

        within(10, () -> assertThat(terminates.get()).as("the second instance is terminated").isEqualTo(2));
    }

    /// v-2068 N1, which fails at 4e68c278d: an EXTERNAL id re-admitted after its first retirement (its new reservation committed) and retired again:
    /// the new reservation is released and its slot returned, whatever the manager remembers of the first incarnation.
    @Test
    void aReadmittedExternalId_isReleasedOnItsSecondRetirement_andItsSlotReturned() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));

        retire(OLD);

        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("the second incarnation's reservation is released").isTrue());
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).as("both slots returned").isEqualTo(3);
        assertThat(lists.get() + terminates.get()).as("no provider call, either incarnation").isZero();
    }

    /// v-2068 N1b, which fails at 4e68c278d: a re-admitted EXTERNAL node that is still a member is not confirmed gone (598476d86: confirmation is
    /// its departure from the membership).
    @Test
    void aReadmittedExternalId_thatIsStillAMember_isNotConfirmedGone() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Member");

        var result = ctmUnderTest.reapRetired(OLD, WEST, false).await();

        assertThat(result.isFailure()).as("a live external node is not confirmed gone").isTrue();
        assertThat(reservation(OLD).isPresent()).as("and keeps its reservation").isTrue();
    }

    /// A node confirmed gone that shows life BEFORE its join is seen (the join is a separate message) is not confirmed gone again, and is not
    /// terminated: the memory describes an incarnation that has ended.
    @Test
    void aConfirmedNodeThatShowsLifeAgain_isNeitherConfirmedGoneNorTerminated() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        reapChainHasEnded();
        var calls = terminates.get() + lists.get();
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        states.put(OLD, "Member");

        var result = ctmUnderTest.reapRetired(OLD, WEST, true).await();

        assertThat(result.isFailure()).as("not confirmed gone while it shows life").isTrue();
        assertThat(terminates.get() + lists.get()).as("and no provider call").isEqualTo(calls);
    }

    /// B3: a provider whose delete is asynchronous (the listing empties 40 ms after the accepted terminate). Confirmed, whichever attempt
    /// the flip lands in, because the node is remembered as seen and terminated.
    @Test
    void aLaggingListingAfterAnAcceptedTerminate_isConfirmed_withNoEvent() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        lagTerminate.set(true);

        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("confirmed: the reservation is released").isTrue());
        advance(1500);

        assertThat(terminates.get()).isGreaterThanOrEqualTo(1);
        assertThat(warnings()).noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
    }

    /// B4: an EXTERNAL node reaped a second time (its reservation was deleted by the first): still no provider call on any path.
    @Test
    void aSecondReapOfAnExternalNode_makesNoProviderCall() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));

        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        retire(OLD);
        advance(1500);

        assertThat(lists.get() + terminates.get()).as("no provider call, first or second reap").isZero();
        assertThat(warnings()).isEmpty();
    }

    /// The release of a counted EXTERNAL reservation treats an empty ledger as inconsistent, exactly as the release of a provider reservation does
    /// (it used to clamp at zero and delete the reservation, hiding the discrepancy). Returning a slot is pinned by the EXTERNAL retirement tests.
    @Test
    void releasingACountedExternalReservation_againstAnEmptyLedger_isRefused_notClamped() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(0, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));

        var refused = lifecycle.releaseExternal(OLD).await();

        assertThat(refused.isFailure()).as("an empty ledger cannot return a slot").isTrue();
        refused.onFailure(cause -> assertThat(cause.message()).contains("inconsistent"));
        assertThat(reservation(OLD).isPresent()).as("and the reservation is kept").isTrue();
    }

    /// B2: a STOPPED instance (Hetzner "off", AWS/GCP/Azure "stopped", Docker "exited") is terminated, with or without a reservation, and its
    /// reservation is released.
    @Test
    void aStoppedInstance_isTerminated_andItsReservationReleased() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(4, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.STOPPING))));

        retire(OLD);

        within(10, () -> assertThat(terminates.get()).as("a stopped VM still bills: terminated").isEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("reservation released").isTrue());
        assertThat(store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated()).isEqualTo(3);
    }

    @Test
    void aStoppedBootstrapNodeWithNoReservation_isTerminated() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.STOPPING))));

        retire(OLD);

        within(10, () -> assertThat(terminates.get()).isEqualTo(1));
    }

    /// B5: the refused-reap chain (a voter that never becomes retirable) ends in the operator event, not a log line.
    @Test
    void aRefusedReapThatNeverClears_endsInTheOperatorEvent() {
        retire(OLD);
        ctmUnderTest.setRetirementRefusal(_ -> Option.some("still an installed voter"));

        within(30, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("still an installed voter")));
        assertThat(terminates.get()).isZero();
    }

    /// M4: the recovery event fires only on a real confirmation: a further failed attempt after the unconfirmed event raises no recovery.
    @Test
    void theRecoveryEvent_firesOnlyOnARealConfirmation() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        retire(OLD);
        within(20, () -> assertThat(raised("instance-termination-unconfirmed")).isTrue());
        retire(OLD);
        advance(2500);

        assertThat(raised("instance-termination-confirmed")).as("still failing: no recovery").isFalse();

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);

        within(15, () -> assertThat(raised("instance-termination-confirmed")).as("confirmed by a real listing + terminate").isTrue());
    }

    // ---- #2062: the manager owns the unconfirmed-termination lifecycle ---------------------------------------------------

    private static InstanceInfo labelled(NodeId node, String id) {
        return new InstanceInfo(InstanceId.instanceId(id).unwrap(),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of("aether.node-id", node.id(), "aether-cluster", "test", "aether-role", "core", "aether-source", "west"),
                                Option.some(node.id()),
                                Option.none());
    }

    /// (a) Every raiser goes through the manager: marking raises the event once, naming the node and the cause.
    @Test
    void reapGivenUp_raisesTheEventOnce_namingTheNodeAndTheCause() {
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "reaper says: provider unreachable");
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "a second raiser");

        within(5, () -> assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).toList())
                            .hasSize(1)
                            .allMatch(w -> w.contains("provider unreachable")));
        assertThat(warnings().stream().filter(w -> w.contains("a second raiser"))).isEmpty();
    }

    /// The provider listed the instance, accepted a terminate, and still listed it afterwards: the node is remembered as seen, and marked. The
    /// listing then FAILS (a re-check that cannot ask closes nothing), so the mark stays open until the test sets what the provider answers. (A mark
    /// whose instance was never listed is not re-checked by listing - see [#aMarkOfAnInstanceNeverListed_isNotRechecked_isNotClosedByTheSuccessor_andSaysSo].)
    private void markAfterSeeingTheInstance(String cause) throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        lagTerminate.set(true);
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("terminate accepted, relisting still shows it").isTrue();
        advance(200);
        lagTerminate.set(false);
        terminates.set(0);
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        lists.set(0);
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, cause);
    }

    /// (b) A node marked from outside is re-checked by the active leader and the recovery fires on a real confirmation.
    @Test
    void aMarkedNode_isRecheckedByTheLeader_andConfirmedWhenItsInstanceIsTerminated() throws Exception {
        markAfterSeeingTheInstance("marked by another raiser");
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        within(15, () -> assertThat(raised("instance-termination-confirmed")).as("recovery on the leader's own re-check").isTrue());
        assertThat(terminates.get()).isEqualTo(1);
    }

    /// (b) The re-check is low-rate and bounded: one attempt per marked node per interval (five provisioning windows = 300 ms here).
    @Test
    void theRecheck_isLowRate_andNeverClearsOnAFailingListing() throws Exception {
        markAfterSeeingTheInstance("marked by another raiser");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        advance(1700);

        assertThat(lists.get()).as("about one listing per 300 ms, not a hot loop").isBetween(2, 12);
        assertThat(raised("instance-termination-confirmed")).isFalse();
    }

    /// v-2068 N3, which fails at 4e68c278d (ruling e9959fa6d(1)): the re-check never terminates, or confirms gone, a node that shows life. A
    /// partitioned worker whose terminate failed while the provider was unreachable is back under its id; the retirement refusal admits workers
    /// unconditionally, so only the liveness check stands between the re-check and a live member. Control inside the run: the same mark, the node
    /// gone, IS terminated and confirmed - the re-check was running, and only the liveness stopped it.
    @Test
    void theRecheck_neverTerminatesOrConfirmsALiveMember() throws Exception {
        markAfterSeeingTheInstance("provider unreachable while it departed");
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        states.put(OLD, "Member");

        advance(1500);

        assertThat(terminates.get()).as("a demonstrably live member is never terminated by the re-check").isZero();
        assertThat(raised("instance-termination-confirmed")).as("nor confirmed gone").isFalse();

        states.remove(OLD);

        within(15, () -> assertThat(raised("instance-termination-confirmed")).as("control: once it is gone the same re-check closes the mark").isTrue());
        assertThat(terminates.get()).as("control: and terminates it").isEqualTo(1);
    }

    private static final org.pragmatica.aether.deployment.cluster.DrainReason DRAIN = org.pragmatica.aether.deployment.cluster.DrainReason.OPERATOR_COMMAND;

    /// Ruling e9959fa6d(1) for the retry chain of every path but the drain-grace backstop (here a departure, NodeRemoved): a failed attempt is retried a
    /// sixth of a provisioning window later (1 s here); a node that shows life in between is not terminated by the retry, and it is not dropped in
    /// silence either (round 4): the operator is told once that it shows life after a failed reap, and the reap is parked for the next SWIM FAULTY.
    @Test
    void aGatedRetry_neverTerminatesANodeThatShowsLifeMeanwhile_andTellsTheOperator() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 6_000L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.onMembershipDecision(MembershipDecision.nodeRemoved(OLD, List.of(CORE)));
        within(10, () -> assertThat(lists.get()).as("the first attempt failed").isGreaterThanOrEqualTo(1));
        states.put(OLD, "Member");
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        within(10, () -> assertThat(warnings()).as("the operator is told").anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("shows life")));
        advance(1500);

        assertThat(terminates.get()).as("the retry found life and stopped: nothing terminated").isZero();
        assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).count()).as("once").isEqualTo(1);

        states.remove(OLD);
        manager.onSwimFaulty(OLD);

        within(10, () -> assertThat(terminates.get()).as("parked, not forgotten: SWIM FAULTY re-arms the reap once the node is gone").isEqualTo(1));
        manager.deactivate();
    }

    /// Round 4, F3 (v-2068 N6): the drain-grace backstop reaps a drained node that did not exit - alive by definition. Its first attempt fails
    /// transiently; its retries are NOT liveness-gated, so the instance is terminated and confirmed.
    @Test
    void aDrainedZombieWhoseFirstReapFails_isRetriedAndConfirmed() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 3_000L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();
        within(10, () -> assertThat(lists.get()).as("the first attempt failed").isGreaterThanOrEqualTo(1));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        within(10, () -> assertThat(terminates.get()).as("the retry is not gated by the zombie's life").isGreaterThanOrEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("and the reap is confirmed").isTrue());
        assertThat(warnings()).as("nothing to tell the operator").noneMatch(w -> w.contains(OLD.id()));
        manager.deactivate();
    }

    /// F3: a zombie whose reap never succeeds ends the bounded chain with the operator event, once - never silence.
    @Test
    void aDrainedZombieWhoseReapNeverSucceeds_endsInTheOperatorEvent_once() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 1_200L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();

        within(30, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("after 12 attempts") && w.contains("provider API down")));
        assertThat(lists.get()).as("the whole bounded chain ran, ungated").isGreaterThanOrEqualTo(13);
        advance(800);

        assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).count()).isEqualTo(1);
        manager.deactivate();
    }

    /// The drain-grace chain's "ungated" mark must not outlive the chain: whichever way the chain ended (confirmed, out of attempts, cancelled by a
    /// rejoin), a LATER departure's retries are gated again. `ended` leaves the chain as the test needs it; the departure then fails its first
    /// attempt, the node shows life, and its retry must stop and tell the operator instead of terminating.
    private void assertALaterDepartureIsGated(ClusterTopologyManager manager, long baselineTerminates) throws Exception {
        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        states.remove(OLD);
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        var before = lists.get();
        manager.onMembershipDecision(MembershipDecision.nodeRemoved(OLD, List.of(CORE)));
        within(10, () -> assertThat(lists.get()).as("the departure's first attempt").isGreaterThan(before));
        states.put(OLD, "Member");
        listing.set(Promise.success(List.of(instance(OLD, "i-9", InstanceStatus.RUNNING))));

        within(10, () -> assertThat(warnings()).as("gated: the operator is told it shows life").anyMatch(w -> w.contains("shows life")));
        advance(500);

        assertThat(terminates.get()).as("and nothing was terminated by the retry").isEqualTo(baselineTerminates);
        manager.deactivate();
    }

    @Test
    void aLaterDeparture_isGatedAgain_afterAZombieChainConfirmed() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 1_200L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        manager.drainNode(OLD, DRAIN).await();
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("the zombie chain confirmed").isTrue());

        assertALaterDepartureIsGated(manager, terminates.get());
    }

    @Test
    void aLaterDeparture_isGatedAgain_afterAZombieChainRanOutOfAttempts() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 1_200L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();
        within(30, () -> assertThat(raised("instance-termination-unconfirmed")).as("the chain ended").isTrue());

        assertALaterDepartureIsGated(manager, terminates.get());
    }

    @Test
    void aLaterDeparture_isGatedAgain_afterAZombieChainWasCancelledByARejoin() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 1_200L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();
        within(10, () -> assertThat(lists.get()).isGreaterThanOrEqualTo(1));
        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));

        assertALaterDepartureIsGated(manager, terminates.get());
    }

    /// Round 5, F4 (v-2068 N8): the rejoin lands while the drained zombie's attempt is IN FLIGHT. That attempt then fails; its retry must not be
    /// re-armed against the NEW incarnation (the chain belongs to the incarnation it began under), so the new incarnation is neither terminated nor marked.
    @Test
    void aRejoinDuringAnInFlightZombieAttempt_neverTerminatesOrMarksTheNewIncarnation() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 3_000L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        Promise<List<InstanceInfo>> inFlight = Promise.promise();
        listing.set(inFlight);
        manager.drainNode(OLD, DRAIN).await();
        within(10, () -> assertThat(lists.get()).as("the zombie attempt is listing").isGreaterThanOrEqualTo(1));

        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        inFlight.fail(EnvironmentError.operationNotSupported("provider API down"));
        var before = lists.get();

        advance(2500);

        assertThat(terminates.get()).as("the rejoined incarnation is never terminated by the old chain").isZero();
        assertThat(lists.get() - before).as("and the old chain made no further attempt").isZero();
        assertThat(warnings()).as("nor marked").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
        manager.deactivate();
    }

    /// The gated twin: a departure's attempt is in flight when the node joins again. Its failure must not re-arm a retry that then finds the new
    /// incarnation alive, parks it and marks it unconfirmed.
    @Test
    void aRejoinDuringAnInFlightGatedAttempt_doesNotMarkTheNewIncarnation() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 3_000L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        Promise<List<InstanceInfo>> inFlight = Promise.promise();
        listing.set(inFlight);
        manager.onMembershipDecision(MembershipDecision.nodeRemoved(OLD, List.of(CORE)));
        within(10, () -> assertThat(lists.get()).as("the departure's attempt is listing").isGreaterThanOrEqualTo(1));

        states.put(OLD, "Member");
        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        inFlight.fail(EnvironmentError.operationNotSupported("provider API down"));

        advance(2500);

        assertThat(warnings()).as("the new incarnation is not marked").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()));
        assertThat(terminates.get()).isZero();
        manager.deactivate();
    }

    private CapacityLedgerValue ledger() {
        return store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap();
    }

    /// An EXTERNAL node is retired (it has left): its release reads the reservation and the ledger, and its commit is held in flight.
    private org.pragmatica.lang.Promise<Unit> externalReleaseInFlight(Promise<Unit> gate) throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        processGate.set(gate);
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);

        time.until(() -> processGate.get() == null, HELD_COMMIT);
        assertThat(reservation(OLD).isPresent()).as("the release is in flight, not committed").isTrue();

        return reap;
    }

    /// Round 6, N9 (v-2068): the operator's node comes back under its still-present reservation and joins - a new incarnation - while the release of
    /// the previous one is in flight. The join re-stamps the reservation, so the stale commit's compare-and-set on the exact value fails: the new incarnation
    /// keeps its reservation and its slot, and nothing is confirmed.
    @Test
    void anExternalReleaseInFlightAtARejoin_leavesTheNewIncarnationsReservationAndSlot() throws Exception {
        var gate = Promise.<Unit> promise();
        var reap = externalReleaseInFlight(gate);

        states.put(OLD, "Member");
        joins(OLD);
        gate.succeed(Unit.unit());
        var result = reap.await();
        advance(300);

        assertThat(result.isFailure()).as("the stale release does not succeed").isTrue();
        assertThat(reservation(OLD).isPresent()).as("the new incarnation keeps its reservation").isTrue();
        assertThat(ledger().allocated()).as("and its slot").isEqualTo(5);
        assertThat(store.getTyped(new AetherKey.CapacityAdmissionKey(OLD), AetherValue.CapacityAdmissionValue.class).map(AetherValue.CapacityAdmissionValue::admissions).or(0L))
            .as("the join bumped the admission marker").isEqualTo(1L);
        assertThat(raised("instance-termination-confirmed")).isFalse();
    }

    /// F5 (v-2068 N9fifo): consensus does not order the rejoin against an in-flight release. Here the release is ordered FIRST: it commits, and the rejoin's
    /// guarded marker bump then fails because the reservation is gone. The rejoin is a FRESH admission: the node ends with a reservation and a slot, and
    /// the ledger counts the live reservations.
    @Test
    void aReleaseOrderedBeforeTheRejoin_leavesTheNewIncarnationAFreshReservationAndSlot() throws Exception {
        var gate = Promise.<Unit> promise();

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        fifoGate.set(gate);
        var submittedBefore = submitted.size();
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        time.until(() -> submitted.size() > submittedBefore, HELD_COMMIT);
        assertThat(reservation(OLD).isPresent()).as("the release is in flight, not committed").isTrue();

        states.put(OLD, "Member");
        joins(OLD);
        advance(200);
        fifoGate.set(null);
        gate.succeed(Unit.unit());
        var result = reap.await();

        within(10, () -> assertThat(reservation(OLD).isPresent()).as("the new incarnation was admitted again").isTrue());
        assertThat(result.isSuccess()).as("the release itself committed first").isTrue();
        assertThat(ledger().allocated()).as("one slot returned by the release, one taken by the re-admission: the ledger counts the live reservation").isEqualTo(5);
        assertThat(reservation(OLD).unwrap().sourceBinding()).as("still an EXTERNAL reservation").isEmpty();
        assertThat(warnings()).as("nothing to refuse").noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));

        states.remove(OLD);
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).as("its own retirement releases it again, with no provider call").isTrue();
        assertThat(ledger().allocated()).isEqualTo(4);
        assertThat(lists.get() + terminates.get()).isZero();
    }

    /// F5: the release was ordered first and the ledger cannot count the slot again (its inventory is incomplete): the re-admission is REFUSED. The operator is
    /// told (never log-only), the node is evicted (a DRAIN command, no reap), and nothing is half-written.
    @Test
    void aRejoinWhoseReadmissionIsRefused_isEvictedWithAnOperatorEvent() throws Exception {
        var gate = Promise.<Unit> promise();

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, false));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        fifoGate.set(gate);
        var submittedBefore = submitted.size();
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        time.until(() -> submitted.size() > submittedBefore, HELD_COMMIT);

        states.put(OLD, "Member");
        joins(OLD);
        advance(200);
        fifoGate.set(null);
        gate.succeed(Unit.unit());
        reap.await();

        within(10, () -> assertThat(warnings()).as("the refusal is an operator event").anyMatch(w -> w.startsWith("external-rejoin-unreconciled:" + OLD.id()) && w.contains("refused")));
        assertThat(requestedDrains).as("and the node is evicted").contains(OLD);
        assertThat(reservation(OLD).isEmpty()).as("no reservation was written for a refused node").isTrue();
        assertThat(ledger().allocated()).as("and the slot the release returned stays returned").isEqualTo(4);
    }

    private void staleReleaseAtARejoinKeepsTheReservation(String binding) throws Exception {
        var gate = Promise.<Unit> promise();

        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", binding, "core", CapacityReservationPhase.OBSERVED));
        processGate.set(gate);
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        time.until(() -> processGate.get() == null, HELD_COMMIT);
        states.put(OLD, "Member");
        joins(OLD);
        gate.succeed(Unit.unit());

        assertThat(reap.await().isFailure()).as("the stale release does not succeed").isTrue();
        assertThat(reservation(OLD).isPresent()).as("and deletes nothing").isTrue();
    }

    /// The same guard on the two release branches the counted-with-a-ledger test does not reach: an UNCOUNTED reservation (a ledger-less cluster) ...
    @Test
    void anUncountedExternalReleaseInFlightAtARejoin_leavesTheReservation() throws Exception {
        staleReleaseAtARejoinKeepsTheReservation(org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.UNCOUNTED_BINDING);
    }

    /// ... and a counted reservation whose ledger is absent.
    @Test
    void aCountedExternalReleaseWithNoLedgerInFlightAtARejoin_leavesTheReservation() throws Exception {
        staleReleaseAtARejoinKeepsTheReservation("");
    }

    private Option<AetherValue.CapacityAdmissionValue> admissionMarker() {
        return store.getTyped(new AetherKey.CapacityAdmissionKey(OLD), AetherValue.CapacityAdmissionValue.class);
    }

    /// Round 9, N11 (v-2068): the EXTERNAL release has already COMMITTED when the rejoin is processed. The reservation is gone; the release remembered it in
    /// the admission marker, so the rejoin is a fresh admission - a reservation and a slot - and the ledger counts the live reservation.
    @Test
    void aReleaseCommittedBeforeTheRejoinIsProcessed_admitsTheNodeAgain() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).isTrue();
        assertThat(reservation(OLD).isEmpty()).as("the release committed").isTrue();
        assertThat(ledger().allocated()).isEqualTo(4);

        states.put(OLD, "Member");
        joins(OLD);

        within(10, () -> assertThat(reservation(OLD).isPresent()).as("the new incarnation was admitted again").isTrue());
        assertThat(ledger().allocated()).as("with its slot: the ledger counts the live reservation").isEqualTo(5);
        assertThat(admissionMarker().map(AetherValue.CapacityAdmissionValue::released).or(Option.none()).isEmpty()).as("nothing left to restore").isTrue();
        assertThat(warnings()).noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));
    }

    /// N11b: the same, for a node whose first join (while admitted) already created the marker.
    @Test
    void aReleaseCommittedBeforeTheRejoin_admitsTheNodeAgain_whenTheMarkerExistsFromItsFirstJoin() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Member");
        joins(OLD);
        within(10, () -> assertThat(admissionMarker().map(AetherValue.CapacityAdmissionValue::admissions).or(0L)).as("the first join created the marker").isEqualTo(1L));
        states.remove(OLD);
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).isTrue();
        assertThat(reservation(OLD).isEmpty()).isTrue();

        states.put(OLD, "Member");
        joins(OLD);

        within(10, () -> assertThat(reservation(OLD).isPresent()).isTrue());
        assertThat(ledger().allocated()).isEqualTo(5);
        assertThat(admissionMarker().map(AetherValue.CapacityAdmissionValue::admissions).or(0L)).as("the re-admission bumped the marker").isEqualTo(2L);
    }

    /// N12 (v-2068): an id whose marker still remembers a released EXTERNAL reservation joins holding a PROVIDER reservation (it was provisioned meanwhile). The
    /// reservation is present, so there is nothing to admit again: no false "unreconciled" alarm, and the reservation and the ledger are untouched.
    @Test
    void aProviderReservedNodeWithAnOldExternalMemory_isNotReportedOrRecounted() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityAdmissionKey(OLD),
            new AetherValue.CapacityAdmissionValue(1L, Option.some(new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED))));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));

        states.put(OLD, "Member");
        joins(OLD);
        advance(500);

        assertThat(warnings()).as("no false alarm").noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));
        assertThat(reservation(OLD).unwrap().sourceBinding()).as("the provider reservation is untouched").isEqualTo(realBinding);
        assertThat(ledger().allocated()).as("and so is the ledger").isEqualTo(5);
    }

    /// Marker lifecycle, case 1 - permanent removal: the ticket the release left is deleted when the node is decommissioned, so a node that never returns
    /// leaves nothing behind and a later node reusing the id cannot be admitted from a stale ticket.
    @Test
    void aDecommissionedNodesMarker_isDeleted_soAReusedIdIsNotAdmittedFromAStaleTicket() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).isTrue();
        assertThat(admissionMarker().flatMap(AetherValue.CapacityAdmissionValue::released).isPresent()).as("the release left a ticket").isTrue();

        ctmUnderTest.onMembershipDecision(MembershipDecision.nodeDecommissioned(OLD, List.of(CORE)));

        within(10, () -> assertThat(admissionMarker().isEmpty()).as("the ticket is deleted with the node").isTrue());
        states.put(OLD, "Member");
        joins(OLD);
        advance(500);
        assertThat(reservation(OLD).isEmpty()).as("a node reusing the id is not admitted from the stale ticket").isTrue();
        assertThat(ledger().allocated()).isEqualTo(4);
    }

    private void retireTheOriginalByAReplacement() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Dead");
        record(new NodeReplacementValue(FRESH, "core", NodeReplacementPhase.RETIRING_OLD, 999_999L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));

        wiring.reconciler().reconcile().await();
        wiring.reconciler().reconcile().await();

        assertThat(committed().unwrap().phase()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(reservation(OLD).isEmpty()).as("released with the reap").isTrue();
    }

    /// Marker lifecycle, case 2 - retired by a replacement: the ticket is REPLACED by a retirement tombstone naming the replacement (the identity is superseded), not
    /// just deleted - a restart of the supposedly gone instance must be recognised (round 10).
    @Test
    void aNodeRetiredByAReplacement_hasItsTicketReplacedByATombstone() {
        retireTheOriginalByAReplacement();

        within(10, () -> assertThat(admissionMarker().flatMap(AetherValue.CapacityAdmissionValue::supersededBy)).as("tombstoned").isEqualTo(Option.some(FRESH.id())));
        assertThat(admissionMarker().flatMap(AetherValue.CapacityAdmissionValue::released).isEmpty()).as("and no ticket to re-admit from").isTrue();
    }

    /// Round 10, N13c (v-2068): a core retired by a replacement restarts and joins again (SWIM promotes it, voter history admits it, no reservation exists). Its identity is
    /// SUPERSEDED: it is refused, evicted and announced naming its replacement - never admitted beside it.
    @Test
    void aReplacementRetiredCoreThatRejoins_isRefusedEvictedAndAnnounced() throws Exception {
        retireTheOriginalByAReplacement();
        within(10, () -> assertThat(admissionMarker().flatMap(AetherValue.CapacityAdmissionValue::supersededBy).isPresent()).isTrue());
        var slots = ledger().allocated();

        requestedDrains.clear();
        states.put(OLD, "Member");
        joins(OLD);

        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("node-retired-identity-rejoined:" + OLD.id()) && w.contains(FRESH.id())));
        assertThat(requestedDrains).as("evicted").contains(OLD);
        assertThat(reservation(OLD).isEmpty()).as("not admitted again").isTrue();
        assertThat(ledger().allocated()).as("no slot taken").isEqualTo(slots);
    }

    /// Round 10 item 2, scoped by round 11 (N14): an EXTERNAL node - one an EXTERNAL replacement record names as the replacement, which outlives the replacement - that joins
    /// with no reservation, no ticket and no tombstone is never left alone silently (here: its reservation was deleted by a rollback, and the operator's node arrives late).
    @Test
    void anExternalNodeJoiningWithNoReservationNoTicketAndNoTombstone_raisesAnOperatorEvent() throws Exception {
        record(new NodeReplacementValue(OLD, "core", NodeReplacementPhase.ROLLED_BACK, 1L, "west", "", NodeReplacementValue.MODE_EXTERNAL, 0, "", 1L));
        states.put(OLD, "Member");
        joins(OLD);

        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("external-rejoin-unreconciled:" + OLD.id()) && w.contains("no capacity reservation")));
        assertThat(reservation(OLD).isEmpty()).isTrue();
    }

    /// N14 (v-2068): a configured core that joins after formation (not a genesis voter) with no reservation is routine: no event.
    @Test
    void aLateConfiguredCoreWithNoReservation_raisesNothing() throws Exception {
        states.put(OLD, "Member");
        joins(OLD);
        advance(500);

        assertThat(warnings()).noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));
    }

    /// N14: a worker the cluster admitted locally joins with no reservation: no event. (Its replacement record, if any, is CTM mode.)
    @Test
    void aLocallyAdmittedWorkerWithNoReservation_raisesNothing() throws Exception {
        record(new NodeReplacementValue(OLD, "worker", NodeReplacementPhase.DONE, 1L, "west", "", NodeReplacementValue.MODE_CTM, 0, "", 1L));
        ctmUnderTest.onWorkerJoin(new WorkerJoinDecision(OLD, "worker", HlcTimestamp.ZERO));
        advance(500);

        assertThat(warnings()).noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));
    }

    /// ... and a configured voter of the first formation, as before.
    @Test
    void aGenesisVotersJoinWithNoReservation_isNotAnEvent() throws Exception {
        ctmUnderTest.setGenesisVoters(() -> List.of(OLD));
        states.put(OLD, "Member");
        joins(OLD);
        advance(500);

        assertThat(warnings()).noneMatch(w -> w.startsWith("external-rejoin-unreconciled:"));
    }

    /// Round 9: the release committed first AND the ledger cannot count the slot again: the rejoin is refused, the operator is told and the node is evicted.
    @Test
    void aReleaseCommittedBeforeTheRejoin_whoseReadmissionIsRefused_isEvictedWithAnOperatorEvent() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, false));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).isTrue();

        states.put(OLD, "Member");
        joins(OLD);

        within(10, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("external-rejoin-unreconciled:" + OLD.id()) && w.contains("refused")));
        assertThat(requestedDrains).as("evicted").contains(OLD);
        assertThat(reservation(OLD).isEmpty()).isTrue();
        assertThat(ledger().allocated()).as("no slot taken").isEqualTo(4);
    }

    /// k10 (v-2068): a re-admission bumps the marker. A release that read the marker BEFORE the node was released and admitted again - the reservation is then
    /// equal to what it read - must not be able to commit against the new incarnation. (A counted reservation is also protected by the ledger's version; an
    /// UNCOUNTED one touches no ledger, so the marker is its only guard.)
    @Test
    void aStaleReleaseThatReadTheMarkerBeforeAReadmission_isRefused() throws Exception {
        var uncounted = org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.UNCOUNTED_BINDING;

        put(new AetherKey.CapacityAdmissionKey(OLD), new AetherValue.CapacityAdmissionValue(1L));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", uncounted, "core", CapacityReservationPhase.OBSERVED));
        var gate = Promise.<Unit> promise();

        processGate.set(gate);
        var stale = ctmUnderTest.reapRetired(OLD, WEST, false);
        time.until(() -> processGate.get() == null, HELD_COMMIT);
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isSuccess()).as("the node is released for real meanwhile").isTrue();
        states.put(OLD, "Member");
        joins(OLD);
        within(10, () -> assertThat(reservation(OLD).isPresent()).as("and admitted again with an equal reservation").isTrue());

        gate.succeed(Unit.unit());

        assertThat(stale.await().isFailure()).as("the stale release is refused").isTrue();
        assertThat(reservation(OLD).isPresent()).as("the new incarnation keeps its reservation").isTrue();
    }

    /// k12 (v-2068): release-first with an UNCOUNTED reservation. The release took no slot, so the fresh admission must not take one either.
    @Test
    void anUncountedReleaseOrderedBeforeTheRejoin_readmitsWithoutTakingASlot() throws Exception {
        var gate = Promise.<Unit> promise();

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD),
            new CapacityReservationValue("west", org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.UNCOUNTED_BINDING, "core", CapacityReservationPhase.OBSERVED));
        fifoGate.set(gate);
        var submittedBefore = submitted.size();
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        time.until(() -> submitted.size() > submittedBefore, HELD_COMMIT);
        states.put(OLD, "Member");
        joins(OLD);
        advance(200);
        fifoGate.set(null);
        gate.succeed(Unit.unit());
        reap.await();

        within(10, () -> assertThat(reservation(OLD).isPresent()).as("admitted again").isTrue());
        assertThat(reservation(OLD).unwrap().sourceBinding()).isEqualTo(org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.UNCOUNTED_BINDING);
        assertThat(ledger().allocated()).as("an uncounted reservation holds no slot: the ledger is untouched").isEqualTo(5);
    }

    /// N9b: afterwards the new incarnation leaves and is retired: a real release (one slot taken, one returned) with no provider call (598476d86).
    @Test
    void afterAStaleExternalRelease_theNewIncarnationsRetirement_makesNoProviderCallAndReturnsItsSlot() throws Exception {
        var gate = Promise.<Unit> promise();
        var reap = externalReleaseInFlight(gate);

        states.put(OLD, "Member");
        joins(OLD);
        gate.succeed(Unit.unit());
        reap.await();

        states.remove(OLD);
        var second = ctmUnderTest.reapRetired(OLD, WEST, false).await();

        assertThat(second.isSuccess()).as("the new incarnation's own retirement releases it").isTrue();
        assertThat(reservation(OLD).isEmpty()).isTrue();
        assertThat(ledger().allocated()).as("one slot taken, one returned").isEqualTo(4);
        assertThat(lists.get() + terminates.get()).as("never a provider call for an operator's node").isZero();
    }

    /// Control: with no rejoin the very same release commits - it deletes the reservation and returns the slot.
    @Test
    void anExternalReleaseWithNoRejoin_stillDeletesAndReturnsTheSlot() throws Exception {
        var gate = Promise.<Unit> promise();
        var reap = externalReleaseInFlight(gate);

        gate.succeed(Unit.unit());

        assertThat(reap.await().isSuccess()).isTrue();
        assertThat(reservation(OLD).isEmpty()).isTrue();
        assertThat(ledger().allocated()).isEqualTo(4);
    }

    /// Round 6, N10: an operator-drained node restarts under its id and joins within the grace. The pending drain belonged to the previous
    /// incarnation: the join cancels it, the operator is told once, and the grace never terminates the new incarnation.
    @Test
    void aRejoinCancelsAPendingDrain_andTheGraceNeverTerminatesTheNewIncarnation() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 1_500L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        manager.drainNode(OLD, DRAIN).await();
        advance(300);
        states.put(OLD, "Member");
        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));

        advance(3000);

        assertThat(terminates.get()).as("the rejoined incarnation is not terminated by a drain issued to its predecessor").isZero();
        assertThat(warnings().stream().filter(w -> w.startsWith("node-drain-cancelled-rejoined:" + OLD.id())).count()).as("the operator is told once").isEqualTo(1);
        assertThat(clearedDrains).as("and the DRAIN command is cleared").contains(OLD);
        manager.deactivate();
    }

    /// The old reap passed its listing and its terminate is in flight when the node joins again. When it completes, it must not enter the
    /// confirmed-reap memory of the new incarnation.
    @Test
    void aReapWhoseTerminateWasInFlightAtARejoin_doesNotVouchForTheNewIncarnation() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        var gate = Promise.<Unit> promise();

        terminateGate.set(gate);
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        within(10, () -> assertThat(terminates.get()).as("the terminate is in flight").isEqualTo(1));

        joins(OLD);
        terminateGate.set(null);
        listing.set(Promise.success(List.of()));
        gate.succeed(Unit.unit());

        assertThat(reap.await().isFailure()).as("the old reap is abandoned, not confirmed").isTrue();

        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        var again = ctmUnderTest.reapRetired(OLD, WEST, false).await();

        assertThat(again.isSuccess()).isTrue();
        assertThat(terminates.get()).as("the new incarnation's instance is terminated, not skipped as already confirmed").isEqualTo(2);
    }

    /// The LAST attempt of a zombie chain is in flight when the node joins again. Its failure ends the chain with the operator event for the
    /// incarnation it began under; that event is not raised for the new incarnation.
    @Test
    void aRejoinDuringTheLastZombieAttempt_doesNotMarkTheNewIncarnation() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 600L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();
        Promise<List<InstanceInfo>> lastAttempt = Promise.promise();

        time.until(() -> {
            if (lists.get() >= 12) {
                listing.set(lastAttempt);
                return true;
            }
            return false;
        }, timeSpan(30).seconds());
        within(10, () -> assertThat(lists.get()).as("the 13th and last attempt is in flight").isEqualTo(13));

        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        lastAttempt.fail(EnvironmentError.operationNotSupported("provider API down"));
        advance(800);

        assertThat(warnings()).as("the old chain's end does not mark the new incarnation").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        manager.deactivate();
    }

    /// A reap that began under the previous incarnation and completes after the rejoin does not vouch for the new one: it must not enter the
    /// confirmed-reap memory, or a later reap of the new incarnation would be skipped.
    @Test
    void aReapThatBeganBeforeARejoin_doesNotVouchForTheNewIncarnation() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        Promise<List<InstanceInfo>> inFlight = Promise.promise();
        listing.set(inFlight);
        var reap = ctmUnderTest.reapRetired(OLD, WEST, false);
        within(10, () -> assertThat(lists.get()).isGreaterThanOrEqualTo(1));

        joins(OLD);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        inFlight.succeed(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING)));
        reap.await();
        var terminatesBefore = terminates.get();

        assertThat(terminatesBefore).as("the old reap's listing completed after the rejoin: it terminates nothing").isZero();
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        var again = ctmUnderTest.reapRetired(OLD, WEST, false).await();

        assertThat(again.isSuccess()).isTrue();
        assertThat(terminates.get()).as("the new incarnation's instance is asked about and terminated, not skipped as already confirmed").isGreaterThan(terminatesBefore);
    }

    /// F3: a rejoin (a new incarnation) cancels the zombie's chain: no further attempt, no event.
    @Test
    void aRejoinMidChain_cancelsTheDrainedZombiesRetries() throws Exception {
        ctmUnderTest.deactivate();
        var manager = newManager(lifecycle, false, 3_000L, warnings);

        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        manager.drainNode(OLD, DRAIN).await();
        within(10, () -> assertThat(lists.get()).isGreaterThanOrEqualTo(1));

        manager.onMembershipDecision(MembershipDecision.nodeJoined(OLD, List.of(CORE, OLD)));
        listing.set(Promise.success(List.of(instance(OLD, "i-2", InstanceStatus.RUNNING))));
        var before = lists.get();

        advance(2000);

        assertThat(lists.get() - before).as("no further attempt after the rejoin").isZero();
        assertThat(terminates.get()).isZero();
        assertThat(warnings()).noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
        manager.deactivate();
    }

    /// Round 4, edge: an empty listing, then a listing that SHOWS the instance (so it is seen), and the attempts still fail. The mark is not the
    /// permanent "terminate it by hand" one: the provider did list the instance.
    @Test
    void aMark_afterAnEmptyListingAndThenAListedInstance_isASeenMark_notAnAbsentOne() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        states.put(OLD, "Member");
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("empty and unseen").isTrue();
        stuck.set(true);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("listed, terminate accepted, still listed").isTrue();

        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "still listed");

        within(10, () -> assertThat(persistedMark(OLD).map(m -> m.seen() && !m.absent()).or(false)).as("seen, and not absent").isTrue());
        assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("confirms it by listing"));
        assertThat(warnings()).noneMatch(w -> w.contains("by hand"));
    }

    /// Round 4, edge: a failing-listing mark that later has an empty listing AND a listed instance is not rewritten as the permanent warning when its
    /// re-check fails: the instance was seen.
    @Test
    void aFailingListingMark_thatWasSeenMeanwhile_isNotUpgradedToTheHandWarning() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        states.put(OLD, "Member");
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "provider unreachable");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        listing.set(Promise.success(List.of()));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("empty and unseen: absent in memory").isTrue();
        stuck.set(true);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("then seen").isTrue();

        states.remove(OLD);
        advance(1500);

        assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::absent).or(true)).as("the re-check failed but the instance was seen: not upgraded").isFalse();
        assertThat(warnings()).noneMatch(w -> w.contains("by hand"));
    }

    /// Ruling e9959fa6d(3): a mark whose instance the provider never listed is not re-checked by listing - ever. It stays an operator warning,
    /// and the warning says the cluster cannot confirm it and the operator must verify and terminate it by hand. (A mark that WAS seen promises
    /// the cluster will confirm it by listing, and does not ask for a hand.)
    @Test
    void aMarkOfAnInstanceNeverListed_isNotRechecked_isNotClosedByTheSuccessor_andSaysSo() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("a listing SUCCEEDED and showed nothing: not confirmed gone").isTrue();
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "never listed");
        within(10, () -> assertThat(persistedMark(OLD).map(m -> !m.seen() && m.absent()).or(false)).as("seen=false, absent=true").isTrue());
        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())
                                                         && w.contains("cannot confirm")
                                                         && w.contains("by hand")));
        var listsBefore = lists.get();

        advance(1500);

        assertThat(lists.get() - listsBefore).as("five re-check intervals passed on the leader: no periodic listing").isZero();

        ctmUnderTest.deactivate();
        listing.set(Promise.success(List.of()));

        newManager(lifecycle, false);
        advance(2500);

        assertThat(lists.get() - listsBefore).as("nor on the successor").isZero();
        assertThat(persistedMark(OLD).isPresent()).as("still open: nothing proves the instance is gone").isTrue();
        assertThat(raised("instance-termination-confirmed")).isFalse();
    }

    /// Amendment A: a listing that FAILED is not absence. A mark that only ever met failing listings is not the permanent operator warning: its text
    /// says the listing is failing, it keeps being re-checked at the normal cadence, and it is confirmed once the provider answers and the instance is
    /// gone. (The control is the test above: a listing that SUCCEEDED and showed nothing is permanent.)
    @Test
    void aMarkThatOnlyMetFailingListings_isRechecked_andConfirmedOnceTheProviderAnswers() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        retire(OLD);
        within(20, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())));

        assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("a failing listing proves nothing") && !w.contains("by hand"));
        // The event is handed off before the mark's write commits: the mark is awaited, not read at the instant the event is seen.
        within(10, () -> assertThat(persistedMark(OLD).map(m -> !m.seen() && !m.absent()).or(false)).as("not seen, and nothing proves it absent").isTrue());
        var before = lists.get();

        within(30, () -> assertThat(lists.get() - before).as("still re-checked at the normal cadence").isGreaterThanOrEqualTo(2));

        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        within(15, () -> assertThat(raised("instance-termination-confirmed")).as("confirmed once the provider answers").isTrue());
        assertThat(terminates.get()).isGreaterThanOrEqualTo(1);
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
    }

    /// A failing-listing mark whose re-check finally gets a SUCCESSFUL listing that shows no instance becomes the permanent operator warning: the
    /// mark is rewritten, the event is raised again asking for a hand, and the re-checks stop.
    @Test
    void aFailingListingMark_becomesOperatorOnly_onceAListingSucceedsAndShowsNothing() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "provider unreachable");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        listing.set(Promise.success(List.of()));

        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::absent).or(false)).as("rewritten as absent").isTrue());
        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("by hand")));
        var before = lists.get();

        advance(1200);

        assertThat(lists.get() - before).as("and no longer re-checked").isZero();
    }

    /// The absence a listing showed belongs to the incarnation it listed: a node that joins again and then meets only failing listings is not the
    /// permanent operator warning its predecessor was.
    @Test
    void aRejoinedNode_doesNotInheritTheAbsenceItsPredecessorWasListedWith() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("a listing succeeded and showed nothing").isTrue();
        joins(OLD);
        states.put(OLD, "Dead");
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        retire(OLD);

        within(20, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::absent).or(true)).as("only failures in this incarnation: not absent").isFalse();
    }

    @Test
    void aMarkOfAnInstanceThatWasListed_promisesTheClusterWillConfirmIt_andAsksForNoHand() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");

        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("confirms it by listing")));
        assertThat(warnings()).noneMatch(w -> w.contains("by hand"));
    }

    /// (c) Ruling e9959fa6d(4): a manager that has just become leader does not mark what its activation replay finds listed - it terminates it. Marking
    /// is for an orphan whose terminate FAILED. A clean orphan reap raises neither event.
    @Test
    void aNewLeader_terminatesAnOrphanFromTheReplay_withoutRaisingAnUnconfirmedEvent() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(labelled(OLD, "i-1"))));

        var successor = newManager(lifecycle, true);

        within(20, () -> assertThat(terminates.get()).isEqualTo(1));
        within(10, () -> assertThat(reservation(OLD).isEmpty()).as("confirmed: the reservation is released").isTrue());
        advance(500);

        assertThat(warnings()).as("tried and confirmed: neither event").noneMatch(w -> w.contains(OLD.id()));
        assertThat(successor).isNotSameAs(ctmUnderTest);
    }

    /// Ruling e9959fa6d(4): UNCONFIRMED means "tried and not confirmed". An orphan whose terminate is still in flight is not marked; it is marked
    /// when its attempts fail (the provider accepted them and the instance is still listed).
    @Test
    void anOrphanFromTheReplay_isMarkedOnlyAfterItsTerminateAttemptsFail() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(labelled(OLD, "i-1"))));
        var gate = Promise.<Unit> promise();

        terminateGate.set(gate);
        newManager(lifecycle, true, 600L, warnings);
        within(20, () -> assertThat(terminates.get()).as("the terminate is in flight").isEqualTo(1));
        advance(800);

        assertThat(raised("instance-termination-unconfirmed")).as("in flight is not 'tried and not confirmed'").isFalse();
        assertThat(persistedMark(OLD).isEmpty()).isTrue();

        stuck.set(true);
        terminateGate.set(null);
        gate.succeed(Unit.unit());

        within(30, () -> assertThat(raised("instance-termination-unconfirmed")).as("raised once the attempts have failed").isTrue());
        assertThat(terminates.get()).as("after more than one attempt").isGreaterThan(1);
    }

    private Option<AetherValue.UnconfirmedTerminationValue> persistedMark(NodeId node) {
        return store.getTyped(new AetherKey.UnconfirmedTerminationKey(node), AetherValue.UnconfirmedTerminationValue.class);
    }

    /// (c) Rulings e9959fa6d(4) and (5). The marks live in the replicated store: written when the node is marked, inherited by the next leader, which
    /// does NOT announce the open mark again (the previous leader's warning is still open), re-checks it at once and, the instance being gone, raises
    /// the recovery and deletes the mark. The recovery is raised by the successor, a node that never raised the warning it closes.
    @Test
    void aMark_survivesALeaderChange_andTheSuccessorClosesTheOldLeadersWarning() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");

        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::seen).or(false)).as("persisted, with the memory that it was seen").isTrue());
        within(5, () -> assertThat(raised("instance-termination-unconfirmed")).isTrue());

        ctmUnderTest.deactivate();
        // The instance disappears while no leader is looking (the provider's delete completed).
        listing.set(Promise.success(List.of()));

        var successorEvents = new java.util.concurrent.CopyOnWriteArrayList<String>();

        newManager(lifecycle, false, 60_000L, successorEvents);

        within(5, () -> assertThat(successorEvents).as("the successor closed a mark it did not write, at once").anyMatch(w -> w.startsWith("instance-termination-confirmed:" + OLD.id())));
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).as("and deleted it").isTrue());
        assertThat(successorEvents).as("without announcing the open mark again").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
        assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).count())
            .as("the old leader's warning is the only one")
            .isEqualTo(1);
    }

    /// Ruling e9959fa6d(4): an inherited mark is not re-raised - not at adoption, and not when the successor's own reap attempts then fail either.
    @Test
    void aSuccessorsFailingReap_doesNotRaiseAgainAMarkItInherited() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        ctmUnderTest.deactivate();
        stuck.set(true);
        listing.set(Promise.success(List.of(labelled(OLD, "i-1"))));
        var successorEvents = new java.util.concurrent.CopyOnWriteArrayList<String>();

        newManager(lifecycle, true, 600L, successorEvents);

        within(30, () -> assertThat(terminates.get()).as("the replay's chain ran its retries out").isGreaterThanOrEqualTo(13));
        advance(500);

        assertThat(successorEvents).as("the mark was inherited: nothing raised again").noneMatch(w -> w.startsWith("instance-termination-unconfirmed:"));
    }

    /// An inherited mark carries the memory that the instance was seen into the successor's own reap, so that a drain on the successor, whose
    /// first listing is empty, is confirmed gone and closes the mark. (The at-once re-check is made to fail first, by an unreachable provider; the periodic one is 15 s away.)
    @Test
    void aSuccessorsOwnReap_remembersWhatTheInheritedMarkSaw() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::seen).or(false)).isTrue());
        ctmUnderTest.deactivate();
        var successorEvents = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var successor = newManager(lifecycle, false, 3_000L, successorEvents);

        advance(500);
        listing.set(Promise.success(List.of()));
        successor.drainNode(OLD, org.pragmatica.aether.deployment.cluster.DrainReason.OPERATOR_COMMAND).await();

        within(10, () -> assertThat(successorEvents).anyMatch(w -> w.startsWith("instance-termination-confirmed:" + OLD.id())));
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
    }

    /// v-2068 checklist 3: adoption re-checks at once. The periodic re-check is 5 minutes away at this size (5 x 60 s) and the retry interval 10 s,
    /// so only an immediate re-check closes the mark inside two seconds.
    @Test
    void aSuccessor_rechecksAnInheritedMarkAtOnce_notAtTheNextPeriodicTick() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        ctmUnderTest.deactivate();
        listing.set(Promise.success(List.of()));

        newManager(lifecycle, false, 60_000L, warnings);

        within(2, () -> assertThat(persistedMark(OLD).isEmpty()).as("closed inside two seconds, long before any periodic tick").isTrue());
    }

    /// v-2068 checklist 3: the recovery of a marked EXTERNAL node by the re-check. EXTERNAL is re-checked by membership, not listing (so
    /// ruling (3) does not exempt it), only once the node has left, and with no provider call. Adopted by a successor whose periodic re-check is
    /// minutes away, so only the direct close can raise the event inside two seconds.
    @Test
    void aMarkedExternalNode_isClosedByTheRecheck_onceItHasLeft_withNoProviderCall() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(5, 1, true));
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        states.put(OLD, "Member");
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "release conflicted");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        advance(1000);

        assertThat(reservation(OLD).isPresent()).as("a member keeps its reservation").isTrue();
        assertThat(raised("instance-termination-confirmed")).isFalse();

        ctmUnderTest.deactivate();
        states.remove(OLD);
        var successorEvents = new java.util.concurrent.CopyOnWriteArrayList<String>();

        newManager(lifecycle, false, 60_000L, successorEvents);

        within(2, () -> assertThat(successorEvents).anyMatch(w -> w.startsWith("instance-termination-confirmed:" + OLD.id())));
        assertThat(reservation(OLD).isEmpty()).as("its reservation is released").isTrue();
        assertThat(lists.get() + terminates.get()).as("no provider call").isZero();
    }

    /// A late failure marks a node whose reap another chain has already confirmed: the re-check closes it from the memory, with no provider call.
    @Test
    void aMarkRaisedAfterTheConfirmation_isClosedByTheRecheck_withoutAProviderCall() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));
        retire(OLD);
        within(10, () -> assertThat(reservation(OLD).isEmpty()).isTrue());
        reapChainHasEnded();
        var calls = lists.get() + terminates.get();

        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "a chain that lost the race");

        within(10, () -> assertThat(raised("instance-termination-confirmed")).isTrue());
        assertThat(lists.get() + terminates.get()).as("closed from the memory").isEqualTo(calls);
    }

    /// Ruling e9959fa6d(2): a node that joins is a new incarnation; the mark of the previous one is dropped, and the re-check never touches the
    /// member (no terminate).
    @Test
    void aNodeThatJoinsAgain_dropsTheMarkOfItsPreviousIncarnation() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        states.put(OLD, "Member");

        joins(OLD);

        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        within(5, () -> assertThat(raised("instance-termination-rejoined")).as("the open warning is closed with the rejoin resolution").isTrue());
        advance(800);
        assertThat(terminates.get()).isZero();
        assertThat(raised("instance-termination-confirmed")).as("nothing was terminated: no confirmation").isFalse();
    }

    /// The dropped mark belongs to the previous incarnation: when the new one is retired and cannot be reaped, the operator is told again.
    @Test
    void aRejoinedNodeThatIsRetiredAgainAndCannotBeReaped_raisesTheEventAgain() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        joins(OLD);
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        retire(OLD);

        within(20, () -> assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).count())
                             .as("once for each incarnation").isEqualTo(2));
    }

    @Test
    void aWorkerThatJoinsAgain_dropsTheMarkOfItsPreviousIncarnation() {
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "never listed");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        ctmUnderTest.onWorkerJoin(new WorkerJoinDecision(OLD, "worker", HlcTimestamp.ZERO));

        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        within(5, () -> assertThat(raised("instance-termination-rejoined")).isTrue());
        assertThat(raised("instance-termination-confirmed")).isFalse();
    }

    private static final String CLEAR_COMMAND = "aether cluster clear-unconfirmed " + "core-old" + " --instance <provider-instance-id|unknown>";
    /// When set, the provider's by-id read answers this instead of looking the id up in the listing.
    private final AtomicReference<Promise<InstanceInfo>> statusOverride = new AtomicReference<>();
    /// Handed to the NEXT provider listing only: holds one re-check's listing in flight while later listings answer normally.
    private final AtomicReference<Promise<List<InstanceInfo>>> oneShotListing = new AtomicReference<>();
    /// Runs once, after the next KV commit through the manager's writer has been applied and before its continuation.
    private final AtomicReference<Runnable> afterProcessHook = new AtomicReference<>();
    /// Runs once, after the first KV commit through the manager's writer that deleted an unconfirmed-termination mark has been applied (the clear's last durable step).
    private final AtomicReference<Runnable> afterMarkDeleteHook = new AtomicReference<>();

    private static boolean deletesAMark(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .filter(KVCommand.LeaderTransaction.class::isInstance)
                       .map(command -> (KVCommand.LeaderTransaction<?, ?>) command)
                       .flatMap(tx -> tx.mutations().stream())
                       .anyMatch(m -> m.key() instanceof AetherKey.UnconfirmedTerminationKey && m.replacement().isEmpty());
    }

    /// What a later leader's re-mark does: a leader transaction that replaces the exact mark it read (a plain put of a leader-authorized value is refused).
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void replaceMark(NodeId node, AetherValue.UnconfirmedTerminationValue expected, AetherValue.UnconfirmedTerminationValue replacement) {
        var key = new AetherKey.UnconfirmedTerminationKey(node);

        store.process(store.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                java.util.UUID.randomUUID().toString(),
                                                                                LEADER,
                                                                                List.of(),
                                                                                List.of(new KVCommand.Mutation<>(key, Option.some(expected), Option.some(replacement)))))));
    }

    /// The sink hands events off asynchronously: a negative assertion moves the clock over what a wrongly raised event would need, then drains
    /// the hand-off.
    private void settle() {
        advance(500);
    }

    /// Moves the clock over `millis` of protocol time, then drains the event hand-off.
    private void advance(long millis) {
        time.advance(timeSpan(millis).millis());
        drainWarnings();
    }

    private boolean clearedWarning(String containing) {
        return warnings().stream().anyMatch(w -> w.startsWith("instance-termination-cleared:" + OLD.id()) && w.contains(containing));
    }

    private boolean anyCleared() {
        return warnings().stream().anyMatch(w -> w.startsWith("instance-termination-cleared:"));
    }

    private long unconfirmedWarnings() {
        return warnings().stream().filter(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id())).count();
    }

    private static Cause refusalOf(Promise<Unit> clear) {
        var result = clear.await();
        var cause = new AtomicReference<Cause>();

        assertThat(result.isFailure()).as("the clear is refused").isTrue();
        result.onFailure(cause::set);

        return cause.get();
    }

    private void markWhileListingFails(NodeId node, String cause) {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        ReapGivenUp.reapGivenUp(ctmUnderTest, node, cause);
        within(10, () -> assertThat(persistedMark(node).isPresent()).isTrue());
    }

    /// A mark whose instance the provider never listed although a listing succeeded: the permanent operator warning, which the leader does not
    /// re-check, so nothing but the test touches it.
    private void absentMark() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).as("a listing SUCCEEDED and showed nothing").isTrue();
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "never listed");
        within(10, () -> assertThat(persistedMark(OLD).map(m -> !m.seen() && m.absent()).or(false)).isTrue());
    }

    private void providerStillShowsTheInstance(InstanceStatus status) {
        stuck.set(true);
        listing.set(Promise.success(List.of(instance(OLD, "i-1", status))));
    }

    /// #2062 operator clear: ONE mark goes, by node id, and nothing else does. The audit event is pinned in full and in order: operator, node, the
    /// instance the operator attests, whether the provider check was overridden, what the provider showed, the instance the cluster knew, the mark's cause.
    @Test
    void clearUnconfirmed_clearsOneMarkAndOnlyThatOne_andTheEventIsPinnedInFull() {
        var other = new NodeId("other-1");

        absentMark();
        ReapGivenUp.reapGivenUp(ctmUnderTest, other, "also never listed");
        within(10, () -> assertThat(persistedMark(other).isPresent()).isTrue());

        var result = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-424242").await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(persistedMark(OLD).isEmpty()).as("the named mark is gone").isTrue();
        assertThat(persistedMark(other).isPresent()).as("the other mark is untouched").isTrue();
        within(5, () -> assertThat(warnings()).contains("instance-termination-cleared:core-old:Operator alice cleared the unconfirmed termination of retired node core-old: "
                                                      + "the operator attests instance i-424242 was verified and terminated by hand "
                                                      + "(forced=false; provider state: no instance listed; by id i-424242: not found; the cluster knew instance: never listed; the mark said: after 12 attempts: never listed)"));
        assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-cleared:")).count()).as("one event, for one node").isEqualTo(1);
    }

    /// A forced clear records that it was forced and what the provider showed (here: it could not be asked), and the instance the cluster had listed.
    @Test
    void clearUnconfirmed_aForcedClear_recordsForcedTheProviderStateAndTheListedInstance() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "bob", "unknown", true).await().isSuccess()).isTrue();

        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-cleared:core-old:Operator bob cleared ")
                                                           && w.contains("attests instance unknown was verified")
                                                           && w.contains("(forced=true; provider state: provider unreachable: ")
                                                           && w.contains("; the cluster knew instance: i-1; the mark said: after 12 attempts: the listing still showed the instance)")));
    }

    /// A node that shows life is never cleared: typed refusal, the mark and its warning stay, no event.
    @Test
    void clearUnconfirmed_isRefusedForANodeThatIsDemonstrablyLive_andClearsNothing() {
        markWhileListingFails(OLD, "never listed");
        states.put(OLD, "Member");

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NodeLive.class);
        assertThat(persistedMark(OLD).isPresent()).as("nothing cleared, even forced").isTrue();
        settle();
        assertThat(anyCleared()).as("no event").isFalse();
    }

    @Test
    void clearUnconfirmed_isRefusedForANodeWithNoMark_withATypedNotMarked() {
        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NotMarked.class);
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// A manager that is not the active leader clears nothing.
    @Test
    void clearUnconfirmed_isRefusedByAManagerThatIsNotActive() {
        markWhileListingFails(OLD, "never listed");
        ctmUnderTest.deactivate();

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NotActive.class);
        assertThat(persistedMark(OLD).isPresent()).isTrue();
    }

    /// A clear that lost to a newer mark (a later incarnation's, a different value) deletes nothing: the delete carries the exact value read.
    /// The fence's refusal is reported as the conflict it is (#2944), not as `Changed`.
    @Test
    void clearUnconfirmed_doesNotDeleteAMarkThatChangedUnderIt() {
        absentMark();
        var read = Map.of(OLD, persistedMark(OLD).unwrap());
        var newer = new AetherValue.UnconfirmedTerminationValue("the next incarnation's mark", false, true);

        ctmUnderTest.setUnconfirmedMarks(() -> read);
        replaceMark(OLD, read.get(OLD), newer);

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.Conflicted.class);
        assertThat(persistedMark(OLD)).as("the newer mark survives").isEqualTo(Option.some(newer));
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// A cleared node is no longer a marked node: the leader stops re-checking it, so nothing is confirmed, re-marked or warned again after the clear.
    @Test
    void clearUnconfirmed_endsTheRecheck_soNothingFollowsTheClear() throws Exception {
        markWhileListingFails(OLD, "never listed");

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();
        listing.set(Promise.success(List.of()));
        advance(1500);

        assertThat(raised("instance-termination-confirmed")).as("the cleared mark is not re-checked into a confirmation").isFalse();
        assertThat(persistedMark(OLD).isEmpty()).as("nor re-marked by a re-check of the cleared node").isTrue();
        assertThat(unconfirmedWarnings()).as("nor warned about again").isEqualTo(1);
    }

    /// v-2125 F1: a re-check whose listing is still in flight when the operator clears; its late result must not re-create the cleared mark or warn again.
    @Test
    void clearUnconfirmed_duringAnInFlightRecheck_isNotResurrectedByTheLateListing() throws Exception {
        markWhileListingFails(OLD, "never listed");
        Promise<List<InstanceInfo>> inFlight = Promise.promise();

        lists.set(0);
        oneShotListing.set(inFlight);
        within(10, () -> assertThat(oneShotListing.get()).as("a re-check listing is in flight").isNull());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        inFlight.succeed(List.of());
        advance(1500);

        assertThat(persistedMark(OLD).isEmpty()).as("the cleared mark stays cleared").isTrue();
        assertThat(unconfirmedWarnings()).as("no second unconfirmed warning after the clear").isEqualTo(1);
    }

    /// v-2125 F1, incarnation fence: a re-check of the FIRST incarnation is still in flight when the node rejoins and is retired again; its late result
    /// belongs to the incarnation that is gone and must not warn about, or rewrite, the second incarnation's mark.
    @Test
    void aRecheckOfAnEarlierIncarnation_isFencedOut_whenItsListingReturnsLate() throws Exception {
        markWhileListingFails(OLD, "first incarnation");
        Promise<List<InstanceInfo>> inFlight = Promise.promise();

        oneShotListing.set(inFlight);
        within(10, () -> assertThat(oneShotListing.get()).as("a re-check listing is in flight").isNull());
        joins(OLD);
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        states.remove(OLD);
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "second incarnation");
        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::cause).or("")).isEqualTo("after 12 attempts: second incarnation"));
        // The second incarnation's own re-check now lists successfully and finds nothing: it is the permanent warning, once, and the node is
        // recorded as listed-absent - the state the earlier incarnation's late result would otherwise act on.
        listing.set(Promise.success(List.of()));
        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::absent).or(false)).isTrue());
        settle();
        var before = unconfirmedWarnings();

        inFlight.succeed(List.of());
        advance(1000);

        assertThat(unconfirmedWarnings()).as("the earlier incarnation's late listing raises nothing").isEqualTo(before);
        assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::cause).or("")).isEqualTo("after 12 attempts: second incarnation");
    }

    /// The node rejoins and is retired again between the clear's commit and its in-memory removal: the later incarnation's in-memory mark stays.
    @Test
    void clearUnconfirmed_keepsALaterIncarnationsInMemoryMark() throws Exception {
        markWhileListingFails(OLD, "first incarnation");
        afterProcessHook.set(() -> {
            joins(OLD);
            states.remove(OLD);
            ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "second incarnation");
        });

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();
        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::cause).or("")).isEqualTo("after 12 attempts: second incarnation"));
        settle();
        var before = unconfirmedWarnings();

        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "third");
        settle();

        assertThat(unconfirmedWarnings()).as("the second incarnation's mark is still held in memory: a repeat mark is silent").isEqualTo(before);
    }

    /// A successor leader does not resurrect a cleared mark: the clear is a committed KV delete, not a memory of the old leader.
    @Test
    void clearUnconfirmed_aSuccessorLeaderDoesNotResurrectTheClearedMark() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();
        ctmUnderTest.deactivate();
        var successorEvents = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var successor = newManager(lifecycle, false, 60L, successorEvents);

        advance(1500);

        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        assertThat(successorEvents).isEmpty();
        assertThat(refusalOf(successor.clearUnconfirmed(OLD, "alice", "i-1", true))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NotMarked.class);
    }

    /// A mark held only in memory (its persist failed) is cleared too: nothing to delete in the store, the in-memory mark goes, and the clear is audited.
    @Test
    void clearUnconfirmed_clearsAMarkThatExistsOnlyInMemory() {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).isTrue();
        ctmUnderTest.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.unavailable());
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "persist failed");
        ctmUnderTest.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.hierarchyStateWriter(() -> store.getTyped(LeaderKey.INSTANCE, LeaderValue.class),
                                                                                                                                key -> store.get(key),
                                                                                                                                this::process));
        within(5, () -> assertThat(unconfirmedWarnings()).isEqualTo(1));
        assertThat(persistedMark(OLD).isEmpty()).as("only in memory").isTrue();

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1").await().isSuccess()).isTrue();

        within(5, () -> assertThat(clearedWarning("the mark said: mark not persisted")).isTrue());
        var before = unconfirmedWarnings();

        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "again");

        within(5, () -> assertThat(unconfirmedWarnings()).as("the in-memory mark is gone: marking again warns again").isEqualTo(before + 1));
    }

    /// Ruling: the provider is asked before the clear, so the clear cannot hide a paid orphan. The instance the cluster would have listed is still
    /// running: refused, naming the instance and its state, whatever the operator attests.
    @Test
    void clearUnconfirmed_isRefusedWhileTheProviderStillListsTheInstance_namingInstanceAndState() {
        absentMark();
        providerStillShowsTheInstance(InstanceStatus.RUNNING);

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));

        assertThat(refusal).isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed(OLD, "i-1", "RUNNING"));
        assertThat(persistedMark(OLD).isPresent()).as("nothing cleared").isTrue();
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// A WRONG instance id, with the node's labelled instance listed, is refused: the lookup is by the node's labels, not by the attested id.
    @Test
    void clearUnconfirmed_aWrongInstanceId_whileTheNodesLabelledInstanceIsListed_isRefused() {
        absentMark();
        providerStillShowsTheInstance(InstanceStatus.RUNNING);

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "mallory", "i-WRONG")))
            .isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed(OLD, "i-1", "RUNNING"));
        assertThat(persistedMark(OLD).isPresent()).isTrue();
    }

    @Test
    void clearUnconfirmed_unknown_whileTheNodesLabelledInstanceIsListed_isRefused() {
        absentMark();
        providerStillShowsTheInstance(InstanceStatus.PROVISIONING);

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown")))
            .isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed(OLD, "i-1", "PROVISIONING"));
        assertThat(persistedMark(OLD).isPresent()).isTrue();
    }

    /// A provider that cannot be asked refuses the clear (fail closed).
    @Test
    void clearUnconfirmed_isRefusedWhenTheProviderCannotBeAsked() {
        absentMark();
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));

        assertThat(refusal).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.ProviderUnreachable.class);
        assertThat(refusal.message()).contains("provider API down");
        assertThat(persistedMark(OLD).isPresent()).isTrue();
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// `force` overrides a listed instance, and the event records forced=true and the state seen.
    @Test
    void clearUnconfirmed_forceOverridesAListedInstance_andTheEventRecordsIt() {
        absentMark();
        providerStillShowsTheInstance(InstanceStatus.RUNNING);

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown", true).await().isSuccess()).isTrue();

        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        within(5, () -> assertThat(clearedWarning("(forced=true; provider state: i-1=RUNNING; ")).isTrue());
    }

    /// Round 2: the instance the operator NAMES is read by id as well. The provider shows it, running, WITHOUT the node's labels: refused.
    @Test
    void clearUnconfirmed_aNamedInstanceFoundWithoutTheNodesLabels_isRefused() {
        absentMark();
        listing.set(Promise.success(List.of(instance(new NodeId("some-other-node"), "i-77", InstanceStatus.RUNNING))));

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77")))
            .isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed(OLD, "i-77", "RUNNING"));
        assertThat(persistedMark(OLD).isPresent()).isTrue();
    }

    @Test
    void clearUnconfirmed_aNamedInstanceFoundTerminated_withNoLabelledInstance_clears() {
        absentMark();
        listing.set(Promise.success(List.of(instance(new NodeId("some-other-node"), "i-77", InstanceStatus.TERMINATED))));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77").await().isSuccess()).isTrue();

        within(5, () -> assertThat(clearedWarning("(forced=false; provider state: no instance listed; by id i-77: TERMINATED; ")).isTrue());
    }

    /// A failing by-id read refuses, although the label lookup is clean: the instance the operator names cannot be shown gone.
    @Test
    void clearUnconfirmed_aFailingByIdRead_refuses_failingClosed() {
        absentMark();
        statusOverride.set(EnvironmentError.operationNotSupported("status API down").promise());

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));

        assertThat(refusal).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.ProviderUnreachable.class);
        assertThat(refusal.message()).contains("status API down").contains("i-1");
        assertThat(persistedMark(OLD).isPresent()).isTrue();
    }

    /// A failing label lookup refuses, although the by-id read is clean.
    @Test
    void clearUnconfirmed_aFailingLabelLookup_refuses_evenWhenTheNamedInstanceIsShownTerminated() {
        absentMark();
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        statusOverride.set(Promise.success(instance(OLD, "i-1", InstanceStatus.TERMINATED)));

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));

        assertThat(refusal).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.ProviderUnreachable.class);
        assertThat(refusal.message()).contains("provider API down");
    }

    /// `unknown` names no id: the by-id read is not made (a failing one would refuse), and the labels alone decide.
    @Test
    void clearUnconfirmed_unknown_doesNotReadById() {
        absentMark();
        statusOverride.set(EnvironmentError.operationNotSupported("status API down").promise());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown").await().isSuccess()).isTrue();
    }

    @Test
    void clearUnconfirmed_forceOverridesAFailingByIdRead_andTheEventSaysSo() {
        absentMark();
        statusOverride.set(EnvironmentError.operationNotSupported("status API down").promise());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();

        within(5, () -> assertThat(clearedWarning("(forced=true; provider state: no instance listed; by id i-1: unreachable: ")).isTrue());
    }

    /// Round 2: an EXTERNAL node's mark that persists (its release is refused as inconsistent against an empty ledger) cannot be checked at any provider:
    /// refused with a cause that says so, unless forced.
    ///
    /// C-CTM4138-1.am5 (1) revised, must-fail (b): the node HOLDS a committed reservation, so the forced clear asks the release, and the release refused as
    /// inconsistent STOPS the clear before the mark delete (am2 (5)): a typed StepFailed, the mark and the reservation stay. The retry after the fault clears
    /// returns the slot once. (Before shape B the clear stood over the refused release and left the reservation.) The manager re-checks only hourly, so that the
    /// departure reap does not return the slot before the retry does.
    @Test
    void clearUnconfirmed_anExternalNode_isRefusedWithACauseThatSaysThereIsNoProviderToCheck_unlessForced() {
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(0, 1, true));
        ctmUnderTest.deactivate();
        var slow = newManager(lifecycle, false, 3_600_000L, warnings);

        ReapGivenUp.reapGivenUp(slow, OLD, "operator's own node");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        var refusal = refusalOf(slow.clearUnconfirmed(OLD, "alice", "unknown"));

        assertThat(refusal).isEqualTo(new ClusterTopologyManager.UnconfirmedClearRefusal.ExternalNodeUnchecked(OLD));
        assertThat(refusal.message()).contains("no provider to check this external node; use --force after confirming it is gone");
        assertThat(persistedMark(OLD).isPresent()).isTrue();

        var stopped = refusalOf(slow.clearUnconfirmed(OLD, "alice", "unknown", true));

        assertThat(stopped).as("am5 (1) (b): the release of a held reservation is refused as inconsistent: the clear stops, typed")
                           .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.StepFailed.class);
        assertThat(persistedMark(OLD).isPresent()).as("am5 (1) (b): the mark stays").isTrue();
        assertThat(reservation(OLD).isPresent()).as("am5 (1) (b): nothing was returned").isTrue();
        assertThat(allocated()).isEqualTo(0);

        replaceLedger(new CapacityLedgerValue(0, 1, true), new CapacityLedgerValue(2, 2, true));
        var retry = slow.clearUnconfirmed(OLD, "alice", "unknown", true).await();

        assertThat(retry.isSuccess()).as("am5 (1) (b): the retry after the fault clears succeeds: " + retry).isTrue();
        within(5, () -> assertThat(reservation(OLD).isEmpty()).as("the slot is returned").isTrue());
        assertThat(allocated()).as("once").isEqualTo(1);
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        slow.deactivate();
    }

    /// C-CTM4138-1.am5 (1) revised, must-fail (a): a node that holds NO committed reservation has nothing to return: the clear succeeds and neither release is
    /// asked, whatever the ledger would answer. The lifecycle the manager runs over is watched, so "never asked" is observed on the call.
    @Test
    void clearUnconfirmed_aForcedClearOfANodeWithNoReservation_succeeds_deletesTheMark_andAsksNoRelease() {
        absentMark();
        ctmUnderTest.deactivate();
        var watched = mock(NodeLifecycleManager.class, AdditionalAnswers.delegatesTo(lifecycle));
        var slow = newManager(watched, false, 3_600_000L, warnings);

        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        assertThat(reservation(OLD).isEmpty()).as("the node holds no reservation").isTrue();
        clearInvocations(watched);

        var answer = slow.clearUnconfirmed(OLD, "alice", "unknown", true).await();

        assertThat(answer.isSuccess()).as("am5 (1) (a): a node with no reservation is cleared: " + answer).isTrue();
        assertThat(persistedMark(OLD).isEmpty()).as("am5 (1) (a): the mark is deleted").isTrue();
        verify(watched, never()).releaseExternal(any());
        verify(watched, never()).releaseAfterOperatorClear(any(), any());
        assertThat(allocated()).as("the ledger is untouched").isEqualTo(3);
        slow.deactivate();
    }

    /// A confirmed reservation as production leaves it: it records the instance the node was observed on (#2146). The provider's read of `i-77` follows
    /// [#listing]: not found while nothing there carries that id.
    private void confirmedReservation() {
        put(new AetherKey.CapacityReservationKey(OLD),
            new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED).withInstanceId("i-77"));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
    }

    private int allocated() {
        return store.getTyped(AetherKey.CapacityLedgerKey.INSTANCE, CapacityLedgerValue.class).unwrap().allocated();
    }

    /// Round 3 (v-2125 D1/D2): the clear's checks are READS. The label lookup finds nothing (the named instance carries other labels), the by-id read finds it
    /// running and the clear is refused: the node's confirmed reservation and the ledger are exactly as they were, while the instance runs.
    @Test
    void clearUnconfirmed_aRefusedClear_leavesTheReservationAndTheLedgerUntouched() {
        absentMark();
        confirmedReservation();
        listing.set(Promise.success(List.of(instance(new NodeId("some-other-node"), "i-77", InstanceStatus.RUNNING))));

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77"))).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed.class);

        assertThat(reservation(OLD).isPresent()).as("the reservation of a node whose instance runs is kept").isTrue();
        assertThat(allocated()).as("and the ledger still counts it").isEqualTo(3);
    }

    /// The capacity is returned by the clear that commits, once every read shows nothing live.
    @Test
    void clearUnconfirmed_aCommittedClear_whenNoReadShowsTheInstanceLive_returnsTheCapacity() {
        absentMark();
        confirmedReservation();

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77").await().isSuccess()).isTrue();

        within(5, () -> assertThat(reservation(OLD).isEmpty()).as("the reservation is released by the committed clear").isTrue());
        assertThat(allocated()).isEqualTo(2);
    }

    /// #2146: the clear names no instance, so its own reads show nothing live, but the machine recorded for the node runs under another label. The slot stays: there
    /// is no proof that the machine is gone. The clear itself completes.
    @Test
    void clearUnconfirmed_aCommittedClear_whileTheRecordedInstanceRuns_keepsTheCapacity() {
        absentMark();
        confirmedReservation();
        listing.set(Promise.success(List.of(instance(new NodeId("some-other-node"), "i-77", InstanceStatus.RUNNING))));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown", true).await().isSuccess()).isTrue();

        assertThat(persistedMark(OLD).isEmpty()).as("the clear completed").isTrue();
        assertThat(reservation(OLD).flatMap(CapacityReservationValue::instanceId)).as("the machine runs: its slot is kept").isEqualTo(Option.some("i-77"));
        assertThat(allocated()).isEqualTo(3);
    }

    /// C-CTM4138-1.am5 (2), the success row AFTER THE DELETE (the name is the pre-shape-B one): the node rejoins after the clear's committed mark delete. Under shape B
    /// the capacity return came BEFORE the delete, so the clear had COMPLETED: it answers success and the capacity was returned once. The in-flight window (the
    /// rejoin before the capacity return) is [#clearUnconfirmed_aNodeThatRejoinsBeforeTheCapacityReturn_keepsItsReservation].
    @Test
    void clearUnconfirmed_aNodeThatRejoinsAfterTheCommit_keepsItsReservation() throws Exception {
        absentMark();
        confirmedReservation();
        afterMarkDeleteHook.set(() -> {
            joins(OLD);
            states.remove(OLD);
        });

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77").await().isSuccess()).as("after the delete: the clear had completed").isTrue();

        settle();
        assertThat(reservation(OLD).isEmpty()).as("after the delete: the capacity return preceded it (completed clear)").isTrue();
        assertThat(allocated()).as("after the delete: the capacity was returned once").isEqualTo(2);
    }

    /// C-CTM4138-1.am5 (2), the success row AFTER THE DELETE (the name is the pre-shape-B one): the node shows life after the mark delete; the clear had completed, so
    /// the capacity was returned once. The in-flight window is [#clearUnconfirmed_aNodeThatShowsLifeBeforeTheCapacityReturn_keepsItsReservation].
    @Test
    void clearUnconfirmed_aNodeThatShowsLifeAfterTheCommit_keepsItsReservation() throws Exception {
        absentMark();
        confirmedReservation();
        afterMarkDeleteHook.set(() -> states.put(OLD, "Member"));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77").await().isSuccess()).as("after the delete: the clear had completed").isTrue();

        settle();
        assertThat(reservation(OLD).isEmpty()).as("after the delete: the capacity return preceded it (completed clear)").isTrue();
        assertThat(allocated()).as("after the delete: the capacity was returned once").isEqualTo(2);
    }

    /// C-CTM4138-1.am5 (2), in flight: the node rejoins BEFORE the capacity return, while the provider is being read (the last asynchronous step ahead of it; the
    /// return's own incarnation and liveness check is synchronous with its commit, so nothing sits between them to hook). The clear does not return the capacity
    /// of the new incarnation: it keeps its reservation and the ledger still counts it.
    @Test
    void clearUnconfirmed_aNodeThatRejoinsBeforeTheCapacityReturn_keepsItsReservation() throws Exception {
        absentMark();
        confirmedReservation();
        Promise<List<InstanceInfo>> held = Promise.promise();

        oneShotListing.set(held);
        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77");

        joins(OLD);
        states.remove(OLD);
        held.succeed(List.of());
        clear.await();

        settle();
        assertThat(reservation(OLD).isPresent()).as("the next incarnation's reservation is not returned by the old incarnation's clear").isTrue();
        assertThat(allocated()).as("and the ledger still counts it").isEqualTo(3);
    }

    /// C-CTM4138-1.am5 (2), in flight: the node shows life BEFORE the capacity return, while the provider is being read: what it holds is kept.
    @Test
    void clearUnconfirmed_aNodeThatShowsLifeBeforeTheCapacityReturn_keepsItsReservation() throws Exception {
        absentMark();
        confirmedReservation();
        Promise<List<InstanceInfo>> held = Promise.promise();

        oneShotListing.set(held);
        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-77");

        states.put(OLD, "Member");
        held.succeed(List.of());

        assertThat(refusalOf(clear)).as("a node that shows life is not cleared").isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NodeLive.class);
        settle();
        assertThat(reservation(OLD).isPresent()).as("a node that shows life keeps its reservation").isTrue();
        assertThat(allocated()).as("and the ledger still counts it").isEqualTo(3);
    }

    /// A forced clear over an instance that is still listed does not return its capacity: a read showed it live.
    @Test
    void clearUnconfirmed_aForcedClearOverALiveInstance_doesNotReturnTheCapacity() {
        absentMark();
        confirmedReservation();
        listing.set(Promise.success(List.of(instance(OLD, "i-1", InstanceStatus.RUNNING))));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();

        settle();
        assertThat(reservation(OLD).isPresent()).isTrue();
        assertThat(allocated()).isEqualTo(3);
    }

    /// A forced clear that could not read the provider does not return the capacity either.
    @Test
    void clearUnconfirmed_aForcedClear_whenAReadFailed_doesNotReturnTheCapacity() {
        absentMark();
        confirmedReservation();
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown", true).await().isSuccess()).isTrue();

        settle();
        assertThat(reservation(OLD).isPresent()).isTrue();
        assertThat(allocated()).isEqualTo(3);
    }

    /// Round 3 (v-2125 D5): the node shows life while the provider is being read. Liveness is asked again at the commit, and the clear is refused.
    @Test
    void clearUnconfirmed_aNodeThatShowsLifeDuringTheProviderReads_isNotCleared() throws Exception {
        absentMark();
        Promise<List<InstanceInfo>> held = Promise.promise();

        oneShotListing.set(held);
        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown");

        states.put(OLD, "Member");
        held.succeed(List.of());

        assertThat(refusalOf(clear)).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NodeLive.class);
        assertThat(persistedMark(OLD).isPresent()).as("nothing cleared").isTrue();
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// The incarnation fence at the commit matters for a mark held only in memory (its persist failed): there is no stored value to fail the delete's
    /// compare-and-set, so only the incarnation tells the clear that the mark it read is the previous incarnation's.
    @Test
    void clearUnconfirmed_aMemoryOnlyMark_ofANodeThatRejoinedDuringTheProviderReads_isNotCleared() throws Exception {
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(3, 1, true));
        assertThat(ctmUnderTest.reapRetired(OLD, WEST, false).await().isFailure()).isTrue();
        ctmUnderTest.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.unavailable());
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "persist failed");
        ctmUnderTest.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.hierarchyStateWriter(() -> store.getTyped(LeaderKey.INSTANCE, LeaderValue.class),
                                                                                                                                key -> store.get(key),
                                                                                                                                this::process));
        assertThat(persistedMark(OLD).isEmpty()).as("only in memory").isTrue();
        Promise<List<InstanceInfo>> held = Promise.promise();

        oneShotListing.set(held);
        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown");

        joins(OLD);
        states.remove(OLD);
        held.succeed(List.of());

        assertThat(refusalOf(clear)).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.Changed.class);
        settle();
        assertThat(anyCleared()).isFalse();
    }

    /// The node rejoined while the provider was being read: a new incarnation, nothing of the old one is cleared (and the new one's mark is not touched).
    @Test
    void clearUnconfirmed_aNodeThatRejoinedDuringTheProviderReads_isNotCleared() throws Exception {
        absentMark();
        Promise<List<InstanceInfo>> held = Promise.promise();

        oneShotListing.set(held);
        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "unknown");

        joins(OLD);
        states.remove(OLD);
        held.succeed(List.of());

        assertThat(refusalOf(clear)).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.Changed.class);
        settle();
        assertThat(anyCleared()).isFalse();
    }


    // ---- v-2125 round-3 probes D1, D2, D5, shipped as red-first tests (red on 54d671e98) ----
    private void reservationFor(NodeId node) {
        put(new AetherKey.CapacityReservationKey(node), new CapacityReservationValue("west", realBinding, "core", CapacityReservationPhase.OBSERVED));
    }

    /// D1: the by-id read finds the instance RUNNING, the labels show none: the clear is refused. Is the node's capacity reservation still held afterwards?
    @Test
    void v2125d_byIdFoundRunning_labelsNone_refused_reservationAndLedgerUntouched() {
        absentMark();
        reservationFor(OLD);
        var before = allocated();
        statusOverride.set(Promise.success(instance(OLD, "i-1", InstanceStatus.RUNNING)));

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));
        assertThat(refusal).isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.InstanceStillListed.class);
        assertThat(reservation(OLD).isPresent()).as("a refused clear must not release the reservation of a running instance").isTrue();
        assertThat(allocated()).as("ledger untouched by a refused clear").isEqualTo(before);
    }

    /// D2: same with the by-id read FAILING (fail-closed refusal): reservation untouched?
    @Test
    void v2125d_byIdFails_labelsNone_refused_reservationAndLedgerUntouched() {
        absentMark();
        reservationFor(OLD);
        var before = allocated();
        statusOverride.set(EnvironmentError.operationNotSupported("status API down").promise());

        var refusal = refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1"));
        assertThat(reservation(OLD).isPresent()).isTrue();
        assertThat(allocated()).isEqualTo(before);
    }

    /// D5: the node shows life while the provider read is in flight (no join decision yet): is it still cleared?
    @Test
    void v2125d_nodeShowsLifeDuringTheProviderRead_isNotCleared() {
        absentMark();
        Promise<InstanceInfo> gate = Promise.promise();
        statusOverride.set(gate);

        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1");

        states.put(OLD, "Member");
        gate.succeed(instance(OLD, "i-1", InstanceStatus.TERMINATED));
        var r = clear.await();
        assertThat(r.isFailure()).as("a node that shows life is never cleared").isTrue();
    }


    // ---- v-2125 regressions, green on 54d671e98 and kept ----
    /// D4: two concurrent clears with the by-id read held: exactly one wins, one event.
    @Test
    void v2125d_twoConcurrentClears_oneWins_oneEvent() {
        absentMark();
        Promise<InstanceInfo> gate = Promise.promise();
        statusOverride.set(gate);

        var a = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1");
        var b = ctmUnderTest.clearUnconfirmed(OLD, "bob", "i-1");

        gate.succeed(instance(OLD, "i-1", InstanceStatus.TERMINATED));
        var ra = a.await();
        var rb = b.await();

        settle();
        assertThat((ra.isSuccess() ? 1 : 0) + (rb.isSuccess() ? 1 : 0)).isEqualTo(1);
        assertThat(warnings().stream().filter(w -> w.startsWith("instance-termination-cleared:")).count()).isEqualTo(1);
    }

    /// D6 (independent re-derivation of F1): a re-check listing in flight when a FORCED clear lands must not re-create the mark.
    @Test
    void v2125d_recheckInFlight_forcedClear_isNotResurrected() throws Exception {
        markWhileListingFails(OLD, "never listed");
        Promise<List<InstanceInfo>> inFlight = Promise.promise();

        lists.set(0);
        oneShotListing.set(inFlight);
        within(10, () -> assertThat(lists.get()).as("the re-check listing is in flight").isGreaterThan(0));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();
        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        inFlight.succeed(List.of());
        advance(1500);

        assertThat(persistedMark(OLD).isEmpty()).as("the cleared mark must stay cleared").isTrue();
        assertThat(unconfirmedWarnings()).as("no second unconfirmed warning").isEqualTo(1);
    }

    /// A FORCED clear while the by-id read finds the instance running: it clears the mark and says so, and it does NOT return the capacity (a read showed the
    /// instance live); the ledger and the reservation stay as they were.
    @Test
    void clearUnconfirmed_aForcedClear_whenTheNamedInstanceRuns_clearsTheMarkButKeepsTheCapacity() {
        absentMark();
        reservationFor(OLD);
        var before = allocated();
        statusOverride.set(Promise.success(instance(OLD, "i-1", InstanceStatus.RUNNING)));

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true).await().isSuccess()).isTrue();

        assertThat(persistedMark(OLD).isEmpty()).isTrue();
        within(5, () -> assertThat(clearedWarning("(forced=true; provider state: no instance listed; by id i-1: RUNNING; ")).isTrue());
        settle();
        assertThat(reservation(OLD).isPresent()).isTrue();
        assertThat(allocated()).isEqualTo(before);
    }

    /// Odd attested ids never throw: a case variant of `unknown` is just an id (not found, so it clears), and so are ids with spaces, non-ASCII or a newline.
    @Test
    void clearUnconfirmed_oddAttestedIds_areIdsLikeAnyOther_andNeverThrow() {
        for (var odd : new String[] {"UNKNOWN", "i 1 ; rm", "\u00e9\u00e9", "i-1\n"}) {
            // A cleared node is attested gone, so a listing that shows nothing no longer raises a doubt: each id is tried on a later life of the node.
            joins(OLD);
            states.remove(OLD);
            absentMark();

            var result = ctmUnderTest.clearUnconfirmed(OLD, "alice", odd).await();

            assertThat(result.isSuccess()).as("attested id [%s]", odd.replace("\n", "\\n")).isTrue();
            within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        }
    }

    private long clearedEvents() {
        return warnings().stream().filter(w -> w.startsWith("instance-termination-cleared:")).count();
    }

    /// v-2125 E3: the commit-time incarnation fence, reachable with a PERSISTED mark. The node rejoins during the (forced) clear's provider read and is marked
    /// again with a byte-equal mark; the delete's compare-and-set on the value cannot tell the two incarnations apart, only the fence can.
    @Test
    void v2125e_aLaterIncarnationsEqualMark_isNotDeletedByAnEarlierClear() {
        markWhileListingFails(OLD, "X");
        Promise<InstanceInfo> gate = Promise.promise();
        statusOverride.set(gate);

        var clear = ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true);

        joins(OLD);
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        states.remove(OLD);
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "X");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        gate.succeed(instance(OLD, "i-1", InstanceStatus.TERMINATED));
        var result = clear.await();

        settle();
        assertThat(result.isFailure()).as("an earlier incarnation's clear is refused").isTrue();
        assertThat(persistedMark(OLD).isPresent()).as("the later incarnation's equal mark survives").isTrue();
        assertThat(clearedEvents()).isZero();
    }

    private void replaceLedger(CapacityLedgerValue expected, CapacityLedgerValue replacement) {
        var key = AetherKey.CapacityLedgerKey.INSTANCE;

        store.process(store.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                java.util.UUID.randomUUID().toString(),
                                                                                LEADER,
                                                                                List.of(),
                                                                                List.of(new KVCommand.Mutation<>(key, Option.some(expected), Option.some(replacement)))))));
    }

    /// Y6: what an external node's reservation is. The operator started the node, so Aether reserved only a slot for it (a reservation with no provider binding,
    /// counted in the ledger). A forced clear returns exactly that slot, through the fenced external release, and makes no provider call.
    @Test
    void clearUnconfirmed_aForcedClearOfAnExternalNode_returnsTheSlotAetherReservedForIt_andMakesNoProviderCall() {
        put(new AetherKey.CapacityReservationKey(OLD), new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED));
        put(AetherKey.CapacityLedgerKey.INSTANCE, new CapacityLedgerValue(0, 1, true));
        ctmUnderTest.deactivate();
        // A manager whose re-check interval is an hour: otherwise the external node's own re-check confirms the mark the moment the ledger is mended.
        var slow = newManager(lifecycle, false, 3_600_000L, warnings);

        ReapGivenUp.reapGivenUp(slow, OLD, "operator's own node");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        replaceLedger(new CapacityLedgerValue(0, 1, true), new CapacityLedgerValue(2, 2, true));
        var providerCalls = lists.get() + terminates.get();

        assertThat(slow.clearUnconfirmed(OLD, "alice", "unknown", true).await().isSuccess()).isTrue();

        within(5, () -> assertThat(reservation(OLD).isEmpty()).as("the external reservation is returned").isTrue());
        assertThat(allocated()).as("with its slot").isEqualTo(1);
        assertThat(lists.get() + terminates.get()).as("no provider call for an external node").isEqualTo(providerCalls);
    }

    /// Y7: the leader gate on the capacity return. A manager that is not the leader returns nothing; the leader (the harness manager) returns the slot.
    @Test
    void releaseAfterOperatorClear_isLeaderGated() {
        confirmedReservation();
        var nonLeader = CapacityControlledLifecycle.capacityControlledLifecycle(delegateLifecycle, CORE, store, this::process, () -> false, () -> 10);

        assertThat(nonLeader.releaseAfterOperatorClear(OLD, WEST).await().isSuccess()).isTrue();

        assertThat(reservation(OLD).isPresent()).as("a non-leader releases nothing").isTrue();
        assertThat(allocated()).isEqualTo(3);
        assertThat(lifecycle.releaseAfterOperatorClear(OLD, WEST).await().isSuccess()).isTrue();
        assertThat(reservation(OLD).isEmpty()).as("the leader returns the slot").isTrue();
        assertThat(allocated()).isEqualTo(2);
    }

    /// An instance the provider lists as TERMINATED is gone: the clear goes through unforced, and the event names what the provider showed.
    @Test
    void clearUnconfirmed_aTerminatedInstanceDoesNotRefuse() {
        absentMark();
        providerStillShowsTheInstance(InstanceStatus.TERMINATED);

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1").await().isSuccess()).isTrue();

        within(5, () -> assertThat(clearedWarning("(forced=false; provider state: i-1=TERMINATED; ")).isTrue());
    }

    /// What the cluster knew of the previous incarnation's instance is not quoted for the next one.
    @Test
    void clearUnconfirmed_doesNotQuoteTheInstanceOfAPreviousIncarnation() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());
        joins(OLD);
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        states.remove(OLD);
        listing.set(EnvironmentError.operationNotSupported("provider API down").promise());
        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "second incarnation");
        within(10, () -> assertThat(persistedMark(OLD).isPresent()).isTrue());

        assertThat(ctmUnderTest.clearUnconfirmed(OLD, "carol", "i-9", true).await().isSuccess()).isTrue();

        within(5, () -> assertThat(clearedWarning("carol")).isTrue());
        assertThat(clearedWarning("the cluster knew instance: never listed")).as("the previous incarnation's i-1 is forgotten").isTrue();
    }

    /// The warning text names the command, with the node id filled in, in all three forms of the warning (seen, never seen, listed-absent).
    @Test
    void theUnconfirmedWarning_namesTheClearCommand_inAllThreeForms() throws Exception {
        markAfterSeeingTheInstance("the listing still showed the instance");
        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("terminate it, then the cluster confirms it by listing") && w.contains(CLEAR_COMMAND)));
    }

    @Test
    void theUnconfirmedWarning_namesTheClearCommand_whenNeverSeen() {
        markWhileListingFails(OLD, "never listed");
        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("a failing listing proves nothing") && w.contains(CLEAR_COMMAND)));
    }

    @Test
    void theUnconfirmedWarning_namesTheClearCommand_whenListedAbsent() {
        absentMark();
        within(5, () -> assertThat(warnings()).anyMatch(w -> w.startsWith("instance-termination-unconfirmed:" + OLD.id()) && w.contains("by hand") && w.contains(CLEAR_COMMAND)));
    }

    /// A clear never touches a mark of a later incarnation: the node rejoins (its mark is dropped) and is retired again (a new mark); a clear after the
    /// rejoin finds nothing to clear.
    @Test
    void clearUnconfirmed_afterARejoin_findsNoMark_andALaterMarkSurvivesAnEarlierClearAttempt() throws Exception {
        markWhileListingFails(OLD, "first incarnation");
        joins(OLD);
        within(5, () -> assertThat(persistedMark(OLD).isEmpty()).isTrue());
        states.remove(OLD);

        assertThat(refusalOf(ctmUnderTest.clearUnconfirmed(OLD, "alice", "i-1", true))).as("the old incarnation's mark is gone: nothing to clear")
            .isInstanceOf(ClusterTopologyManager.UnconfirmedClearRefusal.NotMarked.class);

        ReapGivenUp.reapGivenUp(ctmUnderTest, OLD, "second incarnation");
        within(10, () -> assertThat(persistedMark(OLD).map(AetherValue.UnconfirmedTerminationValue::cause).or("")).isEqualTo("after 12 attempts: second incarnation"));
        settle();
        assertThat(anyCleared()).as("the failed attempt raised nothing").isFalse();
    }

    private final class CountingProvider implements ComputeProvider {
        @Override
        public Promise<org.pragmatica.aether.environment.InstanceInfo> createFrom(ProvisionRequest request) {
            return EnvironmentError.operationNotSupported("create").promise();
        }

        @Override
        public Promise<Unit> terminate(InstanceId id) {
            terminates.incrementAndGet();
            if (terminateGate.get() != null) {
                return terminateGate.get();
            }

            if (stuck.get()) {
                return Promise.unitPromise();
            }

            if (lagTerminate.get()) {
                org.pragmatica.lang.utils.SharedScheduler.schedule(() -> listing.set(Promise.success(List.of())), timeSpan(40).millis());
            } else {
                listing.set(Promise.success(List.of()));
            }

            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances() {
            lists.incrementAndGet();

            var held = oneShotListing.getAndSet(null);

            return held != null
                   ? held
                   : listing.get();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId id) {
            var forced = statusOverride.get();

            if (forced != null) {
                return forced;
            }

            return listing.get()
                          .flatMap(all -> all.stream()
                                             .filter(instance -> instance.id().equals(id))
                                             .findFirst()
                                             .<Promise<InstanceInfo>> map(Promise::success)
                                             .orElseGet(() -> EnvironmentError.instanceNotFound(id).promise()));
        }
    }
}
