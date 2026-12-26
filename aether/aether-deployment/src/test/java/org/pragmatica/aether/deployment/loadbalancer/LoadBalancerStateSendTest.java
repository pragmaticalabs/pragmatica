// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.deployment.loadbalancer;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.environment.LoadBalancerProvider;
import org.pragmatica.aether.environment.LoadBalancerState;
import org.pragmatica.aether.environment.RouteChange;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.react.ReactExecutor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #4548: the leader sends the balancer the state wanted now, one call at a time, and repeats a call that failed or was never
/// answered with the state of that moment. The provider fake KEEPS its targets and replaces them on a route change (the Azure
/// shape), so a harmful call shows in the targets. Timers are a fake seam the test fires by hand: no clock, no thread.
class LoadBalancerStateSendTest {
    private static final Artifact ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final String IP1 = "10.0.0.1";
    private static final String IP2 = "10.0.0.2";

    private final NodeId node1 = NodeId.randomNodeId();
    private final NodeId node2 = NodeId.randomNodeId();
    private final TargetKeepingProvider provider = new TargetKeepingProvider();
    private final HandFiredSeam seam = new HandFiredSeam();
    private KVStore<AetherKey, AetherValue> kvStore;
    private LoadBalancerManager manager;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.DelegateRouter.delegate();
        var topology = new LoadBalancerManagerTest.RecordingTopologyManager();

        router.quiesce();
        topology.register(node1, IP1, 9000);
        topology.register(node2, IP2, 9000);
        kvStore = new KVStore<>(router, LoadBalancerManagerTest.noopSerializer(), null);
        manager = LoadBalancerManager.loadBalancerManager(NodeId.randomNodeId(),
                                                          kvStore,
                                                          topology,
                                                          provider,
                                                          8080,
                                                          ReactExecutor.inline("load-balancer-test"),
                                                          () -> OwnerLifetime.ownerLifetime(seam));
    }

    @Test
    void refusedCall_followedByARouteChange_leavesEveryServingNodeIn() {
        manager.activate().await();
        put(node1, "/a/", "/b/");
        put(node2, "/b/");
        provider.next(Answer.REFUSE);
        put(node1, "/b/");
        put(node2, "/b/");
        seam.fireLive();

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
    }

    @Test
    void nodeServedAgain_whileACallIsOnItsWay_isInAtTheEnd() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.HOLD);
        manager.onNodeDeparture(node1);
        put(node1, "/a/");
        provider.land(0);

        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void callWithoutAnswer_isGivenUp_andRepeated() {
        manager.activate().await();
        provider.next(Answer.HOLD);
        put(node1, "/a/");
        assertThat(provider.targets).as("control: the call has not landed").isEmpty();
        seam.fireLive();
        seam.fireLive();

        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void manyChangesDuringOneCall_leadToOneFurtherCall() {
        manager.activate().await();
        provider.next(Answer.HOLD);
        put(node1, "/a/");
        var before = provider.calls;

        put(node1, "/a/", "/b/");
        put(node2, "/a/");
        put(node2, "/a/", "/c/");
        assertThat(provider.calls).as("one call at a time").isEqualTo(before);
        provider.land(0);

        assertThat(provider.calls).isEqualTo(before + 1);
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
    }

    @Test
    void lastInstanceOfARouteGone_theNodeStaysIn_untilItDeparts() {
        manager.activate().await();
        put(node1, "/a/");
        put(node2, "/b/");
        remove(node1);
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);

        manager.onNodeDeparture(node1);

        assertThat(provider.targets).containsExactly(IP2);
    }

    @Test
    void lostLeadership_endsTheTimer_andSendsNothingAfterwards() {
        manager.activate().await();
        provider.next(Answer.REFUSE);
        put(node1, "/a/");
        assertThat(seam.live()).as("control: a repeat is armed").isEqualTo(1);
        var before = provider.calls;

        manager.deactivate().await();
        assertThat(seam.live()).isZero();
        seam.fireAll();
        put(node2, "/b/");

        assertThat(provider.calls).isEqualTo(before);
    }

    @Test
    void failedFirstCallOfATenure_isRepeated() {
        kvStore.process(kvStore.createBatch(List.of(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node1, ARTIFACT),
                                                                        routes("/a/")))));
        provider.next(Answer.REFUSE);
        manager.activate().await();
        assertThat(provider.targets).as("control: the first call was refused").isEmpty();
        seam.fireLive();

        assertThat(provider.targets).containsExactly(IP1);
    }

    private void put(NodeId node, String... paths) {
        manager.onNodeRoutesPut(new ValuePut<NodeRoutesKey, NodeRoutesValue>(
                new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, ARTIFACT), routes(paths)), Option.none()));
    }

    private void remove(NodeId node) {
        manager.onNodeRoutesRemove(new ValueRemove<>(new KVCommand.Remove<>(NodeRoutesKey.nodeRoutesKey(node, ARTIFACT)), Option.none()));
    }

    private static NodeRoutesValue routes(String... paths) {
        return NodeRoutesValue.nodeRoutesValue(List.of(paths).stream().map(path -> RouteEntry.activeRoute("GET", path, "handle")).toList());
    }

    private enum Answer {
        ACCEPT,
        REFUSE,
        HOLD
    }

    /// Keeps a target set. A route change REPLACES it, as the Azure provider does. An accepted call takes effect at once, a refused
    /// one never, a held one when the test lands it.
    private static final class TargetKeepingProvider implements LoadBalancerProvider {
        private final List<Answer> script = new ArrayList<>();
        private final List<Held> held = new ArrayList<>();
        private Set<String> targets = new HashSet<>();
        private int calls;

        @Contract
        void next(Answer... answers) {
            script.addAll(List.of(answers));
        }

        /// The held call takes effect and is answered with success.
        @Contract
        void land(int index) {
            held.get(index).effect().run();
            held.get(index).answer().succeed(Unit.unit());
        }

        /// The held call is refused without effect.
        @Contract
        void refuse(int index) {
            held.get(index).answer().resolve(Causes.cause("provider refused").result());
        }

        @Override
        public Promise<Unit> onRouteChanged(RouteChange change) {
            return answer(() -> targets = new HashSet<>(change.nodeIps()));
        }

        @Override
        public Promise<Unit> onNodeRemoved(String nodeIp) {
            return answer(() -> targets.remove(nodeIp));
        }

        @Override
        public Promise<Unit> reconcile(LoadBalancerState state) {
            return answer(() -> targets = new HashSet<>(state.activeNodeIps()));
        }

        private Promise<Unit> answer(Runnable effect) {
            calls++;

            return switch (script.isEmpty() ? Answer.ACCEPT : script.removeFirst()) {
                case ACCEPT -> accept(effect);
                case REFUSE -> Causes.cause("provider refused").promise();
                case HOLD -> hold(effect);
            };
        }

        private static Promise<Unit> accept(Runnable effect) {
            effect.run();

            return Promise.unitPromise();
        }

        private Promise<Unit> hold(Runnable effect) {
            var call = new Held(effect, Promise.promise());

            held.add(call);

            return call.answer();
        }

        private record Held(Runnable effect, Promise<Unit> answer) {}
    }

    /// Records every enqueue and runs a wrapper only when the test says so.
    private static final class HandFiredSeam implements OwnerLifetime.Seam {
        private final List<Task> tasks = new ArrayList<>();

        @Override
        public ScheduledFuture<?> enqueue(Runnable wrapper, TimeSpan initialDelay, Option<TimeSpan> period) {
            var task = new Task(wrapper, initialDelay);

            tasks.add(task);

            return task;
        }

        long live() {
            return tasks.stream().filter(task -> !task.isDone()).count();
        }

        List<Long> delaysInSeconds() {
            return tasks.stream().map(task -> task.getDelay(TimeUnit.SECONDS)).toList();
        }

        /// Runs what is armed now; a task armed by such a run waits for the next call.
        @Contract
        void fireLive() {
            tasks.stream().filter(task -> !task.isDone()).toList().forEach(Task::fire);
        }

        /// Runs every wrapper again, cancelled and done ones too: the late timer.
        @Contract
        void fireAll() {
            List.copyOf(tasks).forEach(Task::fire);
        }
    }

    private static final class Task implements ScheduledFuture<Object> {
        private final Runnable wrapper;
        private final TimeSpan delay;
        private boolean cancelled;
        private boolean fired;

        private Task(Runnable wrapper, TimeSpan delay) {
            this.wrapper = wrapper;
            this.delay = delay;
        }

        @Contract
        void fire() {
            fired = true;
            wrapper.run();
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(delay.nanos(), TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = true;

            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return fired || cancelled;
        }

        @Override
        public Object get() {
            throw new AssertionError("nobody waits for a retry timer");
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            throw new AssertionError("nobody waits for a retry timer");
        }
    }
}
