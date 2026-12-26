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
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

/// #4548: the leader sends the balancer the state wanted now, one call at a time, and repeats a call that failed or was never
/// answered with the state of that moment. The provider fake KEEPS its targets and replaces them on a route change (the Azure
/// shape), so a harmful call shows in the targets. Timers are a fake seam the test fires by hand: no clock, no thread.
class LoadBalancerStateSendTest {
    private static final Artifact ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final String IP1 = "10.0.0.1";
    private static final String IP2 = "10.0.0.2";
    private static final String IP3 = "10.0.0.3";
    private static final String FAILED = "[load-balancer-update-failed]";
    private static final String SETTLED = "[load-balancer-update-settled]";

    private final NodeId node1 = NodeId.randomNodeId();
    private final NodeId node2 = NodeId.randomNodeId();
    /// The topology does not know its address until a test registers it.
    private final NodeId stranger = NodeId.randomNodeId();
    private final LoadBalancerManagerTest.RecordingTopologyManager topology = new LoadBalancerManagerTest.RecordingTopologyManager();
    private final TargetKeepingProvider provider = new TargetKeepingProvider();
    private final HandFiredSeam seam = new HandFiredSeam();
    private final BlockingQueue<OperatorWarning> events = new LinkedBlockingQueue<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private LogCapture capture;
    private LogCapture managerCapture;
    private LoadBalancerManager manager;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.DelegateRouter.delegate();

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
        capture = LogCapture.capture(BalancerStateSender.class, Level.INFO, false);
        managerCapture = LogCapture.capture(LoadBalancerManager.LoadBalancerManagerState.Active.class, Level.WARN, false);
        manager.operatorWarnings(OperatorWarningSink.handingOffTo(events::add));
    }

    @AfterEach
    void tearDown() {
        capture.close();
        managerCapture.close();
    }

    @Test
    void refusedCall_followedByARouteChange_leavesEveryServingNodeIn() {
        manager.activate().await();
        put(node1, "/a/");
        put(node2, "/b/");
        provider.next(Answer.REFUSE);
        remove(node1);
        put(node1, "/b/");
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
        store(node1);
        provider.next(Answer.REFUSE);
        manager.activate().await();
        assertThat(provider.targets).as("control: the first call was refused").isEmpty();
        seam.fireLive();

        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void aCallGivenUp_thatSucceedsLate_isFollowedByThePresentState() {
        manager.activate().await();
        provider.next(Answer.HOLD);
        put(node1, "/a/");
        seam.fireLive();
        put(node2, "/b/");
        assertThat(provider.targets).as("control: the newer state is in").containsExactlyInAnyOrder(IP1, IP2);
        var before = provider.calls;

        provider.land(0);

        assertThat(provider.calls).isEqualTo(before + 1);
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
    }

    /// The provider had taken one target out before it refused the rest of the old call.
    @Test
    void aCallGivenUp_thatFailsLateHalfDone_isFollowedByThePresentState() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.HOLD);
        put(node2, "/b/");
        seam.fireLive();
        put(node2, "/b/", "/c/");
        assertThat(provider.targets).as("control: the newer state is in").containsExactlyInAnyOrder(IP1, IP2);
        var before = provider.calls;

        provider.refuseAfterRemoving(0, IP1);

        assertThat(provider.calls).isEqualTo(before + 1);
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
    }

    @Test
    void theLatestCallGivenUp_thatFailsLate_waitsForItsRepeat() {
        manager.activate().await();
        provider.next(Answer.HOLD);
        put(node1, "/a/");
        seam.fireLive();
        var before = provider.calls;

        provider.refuse(0);
        assertThat(provider.calls).isEqualTo(before);
        seam.fireLive();

        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void twoNodesWithOneAddress_theFirstDeparts_theAddressStays() {
        topology.register(stranger, IP1, 9000);
        manager.activate().await();
        put(node1, "/a/");
        put(stranger, "/a/");

        manager.onNodeDeparture(node1);
        assertThat(provider.targets).containsExactly(IP1);

        manager.onNodeDeparture(stranger);
        assertThat(provider.targets).isEmpty();
    }

    @Test
    void nodeThatServesAgainUnderANewAddress_leavesNoOldAddress() {
        manager.activate().await();
        put(node1, "/a/");
        topology.register(node1, IP3, 9000);
        put(node1, "/a/");

        assertThat(provider.targets).containsExactly(IP3);
    }

    @Test
    void noServingNodeHasAKnownAddress_nothingIsSent_untilOneHas() {
        provider.targets = Set.of(IP3);
        store(stranger);
        manager.activate().await();
        assertThat(provider.calls).isZero();
        assertThat(provider.targets).containsExactly(IP3);

        topology.register(stranger, IP3, 9000);
        seam.fireLive();

        assertThat(provider.calls).isEqualTo(1);
        assertThat(provider.targets).containsExactly(IP3);
    }

    /// A publish can leave no instance for a moment: that does not empty the balancer, whether the address is known or not.
    @Test
    void nodeWithoutAKnownAddress_losesItsRoutes_noEmptyStateIsSent() {
        provider.targets = Set.of(IP3);
        store(stranger);
        manager.activate().await();

        remove(stranger);

        assertThat(provider.calls).isZero();
        assertThat(provider.targets).containsExactly(IP3);
    }

    @Test
    void nodeWithoutAKnownAddress_departsAfterItsRoutes_theEmptyStateIsSent() {
        provider.targets = Set.of(IP3);
        store(stranger);
        manager.activate().await();
        remove(stranger);

        manager.onNodeDeparture(stranger);

        assertThat(provider.calls).isEqualTo(1);
        assertThat(provider.targets).isEmpty();
    }

    @Test
    void addressLearnedAfterAFailedCall_isInTheRepeat() {
        manager.activate().await();
        put(node1, "/a/");
        put(stranger, "/b/");
        assertThat(provider.targets).as("the state is sent without the unknown address").containsExactly(IP1);

        provider.next(Answer.REFUSE);
        put(node1, "/a/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);
    }

    /// Its address was learned by a repeat, not by a route put.
    @Test
    void nodeLearnedByARepeat_staysWithoutRoutes_andGoesWhenItDeparts() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(stranger, "/b/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);

        remove(stranger);
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);

        manager.onNodeDeparture(stranger);
        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void nodeLearnedByARepeat_staysWhenItsNextPutNamesNoRoute() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(stranger, "/b/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();

        put(stranger);

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);
    }

    /// The put or remove that takes its last route is the last moment its address is kept.
    @Test
    void nodeLearnedByARepeat_withAPutThatNamesNoRoute_staysWhenTheTopologyForgetsIt() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(stranger, "/b/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();

        put(stranger);
        topology.forget(stranger);
        put(node1, "/a/");

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);
    }

    @Test
    void nodeLearnedByARepeat_withItsRoutesRemoved_staysWhenTheTopologyForgetsIt() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(stranger, "/b/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();

        remove(stranger);
        topology.forget(stranger);
        put(node1, "/a/");

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP3);
    }

    @Test
    void nodeLearnedByARepeat_goesWhenItDepartsWhileServing() {
        manager.activate().await();
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(stranger, "/b/");
        topology.register(stranger, IP3, 9000);
        seam.fireLive();
        assertThat(provider.targets).as("control").containsExactlyInAnyOrder(IP1, IP3);

        manager.onNodeDeparture(stranger);

        assertThat(provider.targets).containsExactly(IP1);
    }

    @Test
    void nodesLeftOut_areNamedInOneWarning_untilTheSetChanges() {
        var second = NodeId.randomNodeId();

        manager.activate().await();
        put(stranger, "/a/");
        seam.fireLive();
        put(node1, "/a/");
        put(node1, "/b/");
        assertThat(managerCapture.messages()).singleElement().asString().contains(stranger.id());

        put(second, "/a/");
        put(node1, "/a/");
        assertThat(managerCapture.messages()).hasSize(2);
        assertThat(managerCapture.messages().getLast()).contains(stranger.id(), second.id());
    }

    @Test
    void theRepeat_sendsTheStateOfThatMoment() {
        manager.activate().await();
        provider.next(Answer.REFUSE);
        put(node1, "/a/");
        provider.next(Answer.REFUSE);
        put(node2, "/b/");
        assertThat(provider.targets).as("control: both calls were refused").isEmpty();
        seam.fireLive();

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
    }

    @Test
    void aChange_doesNotWaitForTheRepeat_andTheLateTimerSendsNothing() {
        manager.activate().await();
        provider.next(Answer.REFUSE);
        put(node1, "/a/");
        put(node2, "/b/");
        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
        assertThat(seam.live()).as("the success ends every timer").isZero();
        var before = provider.calls;

        seam.fireAll();

        assertThat(provider.calls).isEqualTo(before);
    }

    @Test
    void theRepeat_backsOffToFiveMinutes_andNeverEnds() {
        manager.activate().await();
        provider.next(Collections.nCopies(70, Answer.REFUSE).toArray(Answer[]::new));
        put(node1, "/a/");

        for (int i = 0; i < 69; i++) {
            seam.fireLive();
        }

        var repeats = seam.delaysInSeconds().stream().filter(delay -> delay != 30L).toList();

        assertThat(repeats).hasSize(70);
        assertThat(repeats.subList(0, 7)).containsExactly(10L, 20L, 40L, 80L, 160L, 300L, 300L);
        assertThat(repeats.subList(6, 70)).containsOnly(300L);
        seam.fireLive();

        assertThat(provider.targets).containsExactly(IP1);
        assertThat(logged(SETTLED)).isEqualTo(1);
    }

    @Test
    void oneWarning_atTheSecondFailureInARow_settledByTheNextSuccess() throws InterruptedException {
        manager.activate().await();
        provider.next(Answer.REFUSE, Answer.REFUSE, Answer.REFUSE);
        put(node1, "/a/");
        assertThat(logged(FAILED)).as("one failure is not a warning").isZero();

        seam.fireLive();
        assertThat(logged(FAILED)).isEqualTo(1);

        seam.fireLive();
        assertThat(logged(FAILED)).as("the third failure does not repeat it").isEqualTo(1);
        assertThat(logged(SETTLED)).isZero();

        seam.fireLive();
        assertThat(logged(SETTLED)).isEqualTo(1);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_UPDATE_FAILED);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_UPDATE_SETTLED);
    }

    @Test
    void failuresWithASuccessBetween_areNotInARow() {
        manager.activate().await();
        provider.next(Answer.REFUSE, Answer.ACCEPT, Answer.REFUSE);
        put(node1, "/a/");
        seam.fireLive();
        put(node2, "/b/");

        assertThat(seam.live()).as("control: the second refusal arms a repeat").isEqualTo(1);
        assertThat(logged(FAILED)).isZero();
    }

    /// The change made during the refused call is sent at once and accepted, inside the handling of the refusal.
    @Test
    void theWarning_comesBeforeItsRecovery_whenTheNextCallSucceedsAtOnce() throws InterruptedException {
        manager.activate().await();
        provider.next(Answer.REFUSE, Answer.HOLD);
        put(node1, "/a/");
        seam.fireLive();
        put(node2, "/b/");
        provider.refuse(0);

        assertThat(provider.targets).containsExactlyInAnyOrder(IP1, IP2);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_UPDATE_FAILED);
        assertEvent(OperatorWarningCode.LOAD_BALANCER_UPDATE_SETTLED);
    }

    @Test
    void lostLeadership_settlesTheWarning_andStartsNoRunningCallAgain() {
        manager.activate().await();
        provider.next(Answer.REFUSE, Answer.REFUSE, Answer.HOLD);
        put(node1, "/a/");
        seam.fireLive();
        seam.fireLive();
        var before = provider.calls;

        manager.deactivate().await();
        assertThat(logged(SETTLED)).isEqualTo(1);
        provider.land(0);

        assertThat(provider.calls).as("the late answer of the old tenure sends nothing").isEqualTo(before);
        assertThat(logged(SETTLED)).isEqualTo(1);
    }

    private long logged(String code) {
        return capture.messages().stream().filter(line -> line.contains(code)).count();
    }

    private void assertEvent(OperatorWarningCode code) throws InterruptedException {
        var event = events.poll(10, TimeUnit.SECONDS);

        assertThat(event).as("the bound sink got %s", code).isNotNull();
        assertThat(event.code()).isEqualTo(code);
        assertThat(event.subject()).isEqualTo("load-balancer");
    }

    private void put(NodeId node, String... paths) {
        manager.onNodeRoutesPut(new ValuePut<NodeRoutesKey, NodeRoutesValue>(
                new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, ARTIFACT), routes(paths)), Option.none()));
    }

    /// The route is in the store before the leadership begins.
    private void store(NodeId node) {
        kvStore.process(kvStore.createBatch(List.of(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, ARTIFACT), routes("/a/")))));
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

        /// The held call takes one target out and is then refused.
        @Contract
        void refuseAfterRemoving(int index, String nodeIp) {
            targets.remove(nodeIp);
            refuse(index);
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
