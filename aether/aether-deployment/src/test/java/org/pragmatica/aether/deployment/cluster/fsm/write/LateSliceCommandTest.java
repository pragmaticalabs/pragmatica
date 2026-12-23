// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm.write;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.TwoCoreCluster;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentContext;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentEvents;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentState;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentContext;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentEvents;
import org.pragmatica.aether.deployment.node.fsm.NodeDeploymentState;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeRequest;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceActionConfig;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.SliceStore;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.QuorumEstablished;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.fsm.write.WriteFixture.SELF;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: a slice command of the leader that times out and commits late, after newer writes made the slice live, must not touch the live
/// slice. The real leader FSM and the real node FSM run on one core and share one real store, so the applier decides what the late write
/// does. Store notifications are queued and handed to the node, then to the leader, in commit order.
@Timeout(60)
class LateSliceCommandTest {
    private static final Artifact SLICE = Artifact.artifact("org.example:orders-api:1.0.0").unwrap();
    private static final BlueprintId OWNER = BlueprintId.blueprintId("org.example:orders-app:1.0.0").unwrap();
    private static final NodeArtifactKey STATE_KEY = NodeArtifactKey.nodeArtifactKey(SELF, SLICE);
    /// More than three times LOADING's timeout: the leader gives such a load up.
    private static final long STUCK_LOADING_MS = 400_000L;

    private final AtomicLong clock = new AtomicLong(10_000_000L);
    private final MessageRouter.MutableRouter router = MessageRouter.mutable();
    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(router, WriteFixture.stubSerializer(), WriteFixture.stubDeserializer());
    private final TwoCoreCluster cluster = TwoCoreCluster.oneCore(SELF, store);
    private final HostedSlices slices = new HostedSlices();
    private final Queue<Runnable> notifications = new ConcurrentLinkedQueue<>();
    private final List<String> rowChanges = new CopyOnWriteArrayList<>();
    private FsmTestHarness<ClusterDeploymentState, ClusterFsmEvent> leader;
    private FsmTestHarness<NodeDeploymentState, ClusterFsmEvent> node;

    @BeforeEach
    void coreThatLeadsAndHostsOneSlice() {
        KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class)
                            .onPut(NodeArtifactKey.class, this::queuePut)
                            .onRemove(NodeArtifactKey.class, this::queueRemove)
                            .build()
                            .asRouteEntries()
                            .forEach(this::addRoute);
        WriteFixture.commitLeader(store, SELF, 1);
        var slice = ResolvedSlice.resolvedSlice(SLICE, 1, 1, false, Set.of()).unwrap();

        WriteFixture.seed(store,
                          new KVCommand.Put<>(AppBlueprintKey.appBlueprintKey(OWNER),
                                              AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(OWNER,
                                                                                                                      List.of(slice),
                                                                                                                      Option.none()))),
                          new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(SLICE.base()),
                                              SliceTargetValue.sliceTargetValue(SLICE.version(), 1, Option.some(OWNER))));
        Function<Fsm<NodeDeploymentState, ClusterFsmEvent>, NodeDeploymentState> nodeFactory = this::dormantNode;
        Function<Fsm<ClusterDeploymentState, ClusterFsmEvent>, ClusterDeploymentState> leaderFactory = this::dormantLeader;

        node = FsmTestHarness.harness("late-command-node", nodeFactory);
        leader = FsmTestHarness.harness("late-command-leader", leaderFactory);
        node.dispatch(new QuorumEstablished());
    }

    /// The first load hangs, so the leader gives it up: it forgets the instance and writes UNLOAD. That write times out. The next
    /// reconcile finds the instance missing and loads it again, the slice becomes ACTIVE, and then the UNLOAD commits.
    @Test
    void lateUnload_ofAStuckLoad_leavesTheReloadedSliceLive() {
        slices.hangNextLoad();
        leader.dispatch(new ClusterDeploymentEvents.Activate());
        leaderState().reconcile();
        awaitState(SliceState.LOADING);

        clock.addAndGet(STUCK_LOADING_MS);
        cluster.holdNext(putOf(SliceState.UNLOAD));
        leaderState().reconcile();
        assertThat(cluster.pendingCount()).as("control: the UNLOAD of the stuck load timed out").isEqualTo(1);

        leaderState().reconcile();
        awaitState(SliceState.ACTIVE);

        assertLateWriteLeavesTheSliceLive();
    }

    /// The first ACTIVATE times out. The leader's retry, a compare-and-set on the committed LOADED, commits and the slice becomes ACTIVE.
    /// Then the first ACTIVATE, a plain Put, commits. The retry comes after the real backoff of about 5 seconds.
    @Test
    void lateActivate_afterItsRetryCommitted_leavesTheSliceLive() {
        cluster.holdNext(putOf(SliceState.ACTIVATE));
        leader.dispatch(new ClusterDeploymentEvents.Activate());
        leaderState().reconcile();
        awaitState(SliceState.ACTIVE);
        assertThat(cluster.pendingCount()).as("control: the first ACTIVATE timed out").isEqualTo(1);

        assertLateWriteLeavesTheSliceLive();
    }

    /// The first LOAD times out, so the leader forgets the instance. The next reconcile loads it with a new LOAD, the slice becomes
    /// ACTIVE, and then the first LOAD, a plain Put, commits.
    @Test
    void lateLoad_afterASecondLoadCommitted_leavesTheSliceLive() {
        cluster.holdNext(putOf(SliceState.LOAD));
        leader.dispatch(new ClusterDeploymentEvents.Activate());
        leaderState().reconcile();
        assertThat(cluster.pendingCount()).as("control: the first LOAD timed out").isEqualTo(1);

        leaderState().reconcile();
        awaitState(SliceState.ACTIVE);

        assertLateWriteLeavesTheSliceLive();
    }

    private void assertLateWriteLeavesTheSliceLive() {
        settle();
        var slotsBefore = cluster.slotCount();
        rowChanges.clear();
        slices.calls.clear();

        cluster.deliverPending();
        var rowAfterDelivery = cluster.stored(STATE_KEY);
        settle();

        assertThat(cluster.slotCount()).as("control: the late write took its slot").isGreaterThan(slotsBefore);
        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(rowAfterDelivery).as("the row right after the late write").isEqualTo(NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE, 0L));
            softly.assertThat(rowChanges).as("changes of the row caused by the late write").isEmpty();
            softly.assertThat(slices.calls).as("what the node did to the live slice").isEmpty();
        });
    }

    private void awaitState(SliceState state) {
        await().atMost(Duration.ofSeconds(20)).until(() -> !deliverNotifications() && storedState().equals(Option.some(state)));
    }

    /// Hands out notifications until none arrives for a while: the FSMs answer some of them on other threads.
    private void settle() {
        await().atMost(Duration.ofSeconds(20)).during(Duration.ofMillis(500)).until(() -> !deliverNotifications());
    }

    /// True when there was something to hand out.
    private boolean deliverNotifications() {
        var delivered = false;

        for (var next = notifications.poll(); next != null; next = notifications.poll()) {
            next.run();
            delivered = true;
        }

        return delivered;
    }

    private Option<SliceState> storedState() {
        return store.get(STATE_KEY)
                    .filter(NodeArtifactValue.class::isInstance)
                    .map(NodeArtifactValue.class::cast)
                    .map(NodeArtifactValue::state);
    }

    private static Predicate<KVCommand<AetherKey>> putOf(SliceState state) {
        return command -> command instanceof KVCommand.Put<AetherKey, ?> put
                          && put.value() instanceof NodeArtifactValue value
                          && value.state() == state;
    }

    private void queuePut(ValuePut<NodeArtifactKey, NodeArtifactValue> put) {
        rowChanges.add(put.cause().value().state().name());
        notifications.add(() -> node.dispatch(new NodeDeploymentEvents.NodeArtifactPutReceived(put)));
        notifications.add(() -> leader.dispatch(new ClusterDeploymentEvents.NodeArtifactPutReceived(put)));
    }

    private void queueRemove(ValueRemove<NodeArtifactKey, NodeArtifactValue> remove) {
        rowChanges.add("removed");
        notifications.add(() -> node.dispatch(new NodeDeploymentEvents.NodeArtifactRemoveReceived(remove)));
        notifications.add(() -> leader.dispatch(new ClusterDeploymentEvents.NodeArtifactRemoveReceived(remove)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void addRoute(MessageRouter.Entry<?> entry) {
        entry.entries().forEach(route -> router.addRoute((Class) route.first(), (Consumer) route.last()));
    }

    private ClusterDeploymentState.Active leaderState() {
        return WriteFixture.active(leader);
    }

    private ClusterDeploymentState dormantLeader(Fsm<ClusterDeploymentState, ClusterFsmEvent> fsm) {
        return new ClusterDeploymentContext(fsm,
                                            SELF,
                                            cluster,
                                            store,
                                            router,
                                            WriteFixture.stubTopologyManager(SELF),
                                            WriteFixture.stubSchemaOrchestrator(),
                                            () -> Set.of(SELF),
                                            () -> Set.of(SELF),
                                            Set::of,
                                            Set.of(SELF),
                                            DeploymentAtomicity.ALL_OR_NOTHING,
                                            3,
                                            timeSpan(300).seconds(),
                                            clock::get).dormant();
    }

    private NodeDeploymentState dormantNode(Fsm<NodeDeploymentState, ClusterFsmEvent> fsm) {
        return new NodeDeploymentContext(fsm,
                                         SELF,
                                         new NodeAddress("localhost", 9000),
                                         slices,
                                         SliceActionConfig.sliceActionConfig(),
                                         SliceCodec.sliceCodec(List.of()),
                                         cluster,
                                         store,
                                         new NothingServed(),
                                         router,
                                         Option.none(),
                                         Option.none(),
                                         timeSpan(120).seconds(),
                                         timeSpan(2).seconds(),
                                         clock::get,
                                         Option::none).dormant();
    }

    /// Loads, activates and unloads at once and records what it was asked; one load can be made to hang.
    private static final class HostedSlices implements SliceStore {
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<LoadedSlice> loaded = new CopyOnWriteArrayList<>();
        private final AtomicBoolean hangs = new AtomicBoolean();

        void hangNextLoad() {
            hangs.set(true);
        }

        @Override public List<LoadedSlice> loaded() {return List.copyOf(loaded);}

        @Override public Promise<LoadedSlice> loadSlice(Artifact artifact) {
            calls.add("load");

            return hangs.getAndSet(false) ? Promise.promise() : Promise.success(host(artifact));
        }

        private LoadedSlice host(Artifact artifact) {
            var slice = new Hosted(artifact);

            loaded.remove(slice);
            loaded.add(slice);

            return slice;
        }

        @Override public Promise<LoadedSlice> activateSlice(Artifact artifact) {
            calls.add("activate");

            return Promise.success(new Hosted(artifact));
        }

        @Override public Promise<LoadedSlice> deactivateSlice(Artifact artifact) {
            calls.add("deactivate");

            return Promise.success(new Hosted(artifact));
        }

        @Override public Promise<Unit> unloadSlice(Artifact artifact) {
            calls.add("unload");
            loaded.remove(new Hosted(artifact));

            return Promise.unitPromise();
        }

        @Override public Option<ConfigurationProvider> sliceComposite(Artifact artifact) {return Option.none();}
    }

    private record Hosted(Artifact artifact) implements SliceStore.LoadedSlice {
        @Override public Slice slice() {
            return new Slice() {
                @Override public List<SliceMethod<?, ?>> methods() {return List.of();}
            };
        }
    }

    private static final class NothingServed implements InvocationHandler {
        @Override public void onInvokeRequest(InvokeRequest request) {}

        @Override public void registerSlice(Artifact artifact, SliceBridge bridge) {}

        @Override public void unregisterSlice(Artifact artifact) {}

        @Override public Option<SliceBridge> localSlice(Artifact artifact) {return Option.none();}

        @Override public Option<SliceBridge> findBridgeByClassLoader(ClassLoader classLoader) {return Option.none();}

        @Override public Option<InvocationMetricsCollector> metricsCollector() {return Option.none();}
    }
}
