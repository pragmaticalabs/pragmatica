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
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #4548: a route or node removal the balancer's provider refuses is tried again, by a timer and with the next change, until it
/// succeeds, the target is served again, or the leadership ends. The timer is a fake seam the test fires by hand: no clock, no thread.
class LoadBalancerRemovalRetryTest {
    private static final Artifact ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final String FAILED = "[load-balancer-removal-failed]";
    private static final String SETTLED = "[load-balancer-removal-settled]";

    private final NodeId node1 = NodeId.randomNodeId();
    private final NodeId node2 = NodeId.randomNodeId();
    private final RefusingProvider provider = new RefusingProvider();
    private final HandFiredSeam seam = new HandFiredSeam();
    private final BlockingQueue<OperatorWarning> events = new LinkedBlockingQueue<>();
    private LoadBalancerManager manager;
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.DelegateRouter.delegate();
        var topology = new LoadBalancerManagerTest.RecordingTopologyManager();

        router.quiesce();
        topology.register(node1, "10.0.0.1", 9000);
        topology.register(node2, "10.0.0.2", 9000);
        capture = LogCapture.capture(OpenRemovals.class, Level.INFO, false);
        manager = LoadBalancerManager.loadBalancerManager(NodeId.randomNodeId(),
                                                          new KVStore<AetherKey, AetherValue>(router,
                                                                                              LoadBalancerManagerTest.noopSerializer(),
                                                                                              null),
                                                          topology,
                                                          provider,
                                                          8080,
                                                          ReactExecutor.inline("load-balancer-test"),
                                                          () -> OwnerLifetime.ownerLifetime(seam));
        manager.operatorWarnings(OperatorWarningSink.handingOffTo(events::add));
        manager.activate().await();
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void refusedRouteRemoval_isRetriedByTheTimer_andEndsWithTheFirstSuccess() {
        provider.refusals = 1;
        serveAndRemoveRoute();

        assertThat(provider.routeRemovals).as("the refused removal waits for the timer").containsExactly("/api/a/");
        seam.fireLive();

        assertThat(provider.routeRemovals).containsExactly("/api/a/", "/api/a/");
        assertThat(seam.live()).as("nothing is open after the success").isZero();
        assertThat(capture.messages()).noneMatch(line -> line.contains(FAILED) || line.contains(SETTLED));
    }

    @Test
    void refusedNodeRemoval_isRetriedByTheTimer_andEndsWithTheFirstSuccess() {
        provider.refusals = 1;
        serveAndDepart();

        assertThat(provider.nodeRemovals).as("the refused removal waits for the timer").containsExactly("10.0.0.1");
        seam.fireLive();

        assertThat(provider.nodeRemovals).containsExactly("10.0.0.1", "10.0.0.1");
        assertThat(seam.live()).as("nothing is open after the success").isZero();
    }

    @Test
    void refusedRemoval_isRetriedWithTheNextChange_beforeTheTimer() {
        provider.refusals = 1;
        serveAndRemoveRoute();
        put(node2, "/api/b/");

        assertThat(provider.routeRemovals).containsExactly("/api/a/", "/api/a/");
        seam.fireLive();

        assertThat(provider.routeRemovals).as("the late timer finds nothing open").hasSize(2);
    }

    @Test
    void refusedRemoval_warnsOnceAtTheSecondFailure_andReportsTheRecovery() throws InterruptedException {
        provider.refusals = 3;
        serveAndRemoveRoute();
        assertThat(logged(FAILED)).as("one failure is not a warning").isZero();

        seam.fireLive();
        assertThat(logged(FAILED)).isEqualTo(1);

        seam.fireLive();
        assertThat(logged(FAILED)).as("the third failure does not repeat it").isEqualTo(1);
        assertThat(logged(SETTLED)).isZero();

        seam.fireLive();
        assertThat(logged(SETTLED)).isEqualTo(1);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_REMOVAL_FAILED);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_REMOVAL_SETTLED);
    }

    @Test
    void routeServedAgain_isNotRemovedByTheLateTimer_andClosesTheWarning() {
        provider.refusals = 2;
        serveAndRemoveRoute();
        seam.fireLive();
        assertThat(provider.routeRemovals).as("control: two refused removals").hasSize(2);

        put(node1, "/api/a/");
        seam.fireAll();

        assertThat(provider.routeRemovals).hasSize(2);
        assertThat(logged(SETTLED)).isEqualTo(1);
    }

    @Test
    void nodeServedAgain_isNotRemovedByTheLateTimer() {
        provider.refusals = 1;
        serveAndDepart();
        put(node1, "/api/a/");
        seam.fireAll();

        assertThat(provider.nodeRemovals).containsExactly("10.0.0.1");
    }

    @Test
    void lostLeadership_endsTheRetries_andClosesTheWarning() {
        provider.refusals = 2;
        serveAndRemoveRoute();
        seam.fireLive();
        manager.deactivate().await();

        assertThat(seam.live()).as("the armed retry was cancelled").isZero();
        assertThat(logged(SETTLED)).isEqualTo(1);
        seam.fireAll();

        assertThat(provider.routeRemovals).as("a timer past its cancel removes nothing").hasSize(2);
    }

    @Test
    void refusedRemoval_backsOffAndStopsTheTimerAfterEightTries_thenWaitsForAChange() {
        provider.refusals = 9;
        serveAndRemoveRoute();

        for (int i = 0; i < OpenRemovals.TIMED_RETRIES; i++) {
            seam.fireLive();
        }

        assertThat(seam.delaysInSeconds()).containsExactly(10L, 20L, 40L, 80L, 160L, 300L, 300L, 300L);
        assertThat(seam.live()).isZero();
        assertThat(provider.routeRemovals).hasSize(9);

        put(node2, "/api/b/");

        assertThat(provider.routeRemovals).as("the next change still retries it").hasSize(10);
    }

    private void assertEvent(OperatorWarningCode code) throws InterruptedException {
        var event = events.poll(10, TimeUnit.SECONDS);

        assertThat(event).as("the bound sink got %s", code).isNotNull();
        assertThat(event.code()).isEqualTo(code);
        assertThat(event.subject()).isEqualTo("route GET /api/a/");
    }

    private long logged(String code) {
        return capture.messages().stream().filter(line -> line.contains(code)).count();
    }

    private void serveAndRemoveRoute() {
        put(node1, "/api/a/");
        manager.onNodeRoutesRemove(new ValueRemove<>(new KVCommand.Remove<>(NodeRoutesKey.nodeRoutesKey(node1, ARTIFACT)), Option.none()));
    }

    private void serveAndDepart() {
        put(node1, "/api/a/");
        manager.onNodeDeparture(node1);
    }

    private void put(NodeId node, String path) {
        manager.onNodeRoutesPut(new ValuePut<NodeRoutesKey, NodeRoutesValue>(
                new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, ARTIFACT),
                                    NodeRoutesValue.nodeRoutesValue(List.of(RouteEntry.activeRoute("GET", path, "handle")))),
                Option.none()));
    }

    /// Refuses the first `refusals` removals and records every removal; a route change that still names nodes is no removal.
    private static final class RefusingProvider implements LoadBalancerProvider {
        private final List<String> routeRemovals = new ArrayList<>();
        private final List<String> nodeRemovals = new ArrayList<>();
        private int refusals;

        @Override
        public Promise<Unit> onRouteChanged(RouteChange change) {
            return change.nodeIps().isEmpty()
                   ? removal(routeRemovals, change.pathPrefix())
                   : Promise.unitPromise();
        }

        @Override
        public Promise<Unit> onNodeRemoved(String nodeIp) {
            return removal(nodeRemovals, nodeIp);
        }

        @Override
        public Promise<Unit> reconcile(LoadBalancerState state) {
            return Promise.unitPromise();
        }

        private Promise<Unit> removal(List<String> recorded, String target) {
            recorded.add(target);

            return refusals-- > 0
                   ? Causes.cause("provider refused").promise()
                   : Promise.unitPromise();
        }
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
