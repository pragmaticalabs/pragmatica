/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.pragmatica.consensus.topology;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2306: the topology's quorum edge counts INSTALLED VOTERS only. A core member outside the installed roster (an
/// observer, such as an auto-heal replacement still joining) is in the membership view's counts but cannot vote, so it
/// must not make two surviving voters of five look like a quorum: the engine could not commit and the node would
/// neither pause nor report the loss. Counting the observer (dropping the intersection in `haveQuorum`) turns the
/// first test red.
class TopologyObserverVoterQuorumTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId A = nodeId("node-a").unwrap();
    private static final NodeId B = nodeId("node-b").unwrap();
    private static final NodeId C = nodeId("node-c").unwrap();
    private static final NodeId D = nodeId("node-d").unwrap();
    private static final NodeId OBSERVER = nodeId("node-observer").unwrap();
    private static final VoterConfiguration FIVE_VOTERS = new VoterConfiguration(0, new ClusterConfig(List.of(SELF, A, B, C, D)));

    private static NodeInfo info(NodeId id, int port) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("localhost", port).unwrap());
    }

    /// 5 configured cores, `quorumSize() == 3`; a short reconcile interval so the periodic evaluation re-reads the view.
    private static TopologyConfig fiveCoreConfig() {
        return new TopologyConfig(SELF,
                                  5,
                                  timeSpan(50).millis(),
                                  timeSpan(1).seconds(),
                                  List.of(info(SELF, 7000), info(A, 7001), info(B, 7002), info(C, 7003), info(D, 7004)));
    }

    private record View(Set<NodeId> members, int healthy) implements MembershipView {
        View(Set<NodeId> members) {
            this(members, members.size());
        }

        @Override public Set<NodeId> coreMemberIds() { return members; }

        @Override public Set<NodeId> onDutyMemberIds() { return members; }

        @Override public int healthyOnDutyCount() { return healthy; }

        @Override public int desiredCoreSize() { return 5; }
    }

    private static final class Source implements GenerationSnapshotSource {
        private final AtomicReference<Option<MembershipView>> view = new AtomicReference<>(Option.none());
        private final AtomicReference<Runnable> afterRead = new AtomicReference<>(() -> {});

        void show(Set<NodeId> members) { view.set(Option.some(new View(members))); }

        void show(Set<NodeId> members, int healthy) { view.set(Option.some(new View(members, healthy))); }

        /// Runs `action` once, between the next read of the view and its use by the reader.
        void afterNextRead(Runnable action) { afterRead.set(action); }

        @Override public Option<MembershipView> currentMembershipView() {
            var read = view.get();

            afterRead.getAndSet(() -> {}).run();
            return read;
        }

        @Override public long observedRabiaTerm() { return 0L; }
    }

    private final List<ClusterStateNotification> notifications = new CopyOnWriteArrayList<>();
    private final Source source = new Source();
    private final AtomicReference<Runnable> onDelivery = new AtomicReference<>(() -> {});

    private TopologyObserver startedObserverWithFiveVotersAndAFullView() {
        return startedObserverWithFiveVotersAndAFullView(0L);
    }

    /// `deliveryDelayMillis` delays the routed notification after the quorum bit has flipped: the observer flips the bit first and
    /// routes afterwards, so a test that reads the bit and then expects the notification races the router. A delay makes that race
    /// the rule instead of the exception.
    private TopologyObserver startedObserverWithFiveVotersAndAFullView(long deliveryDelayMillis) {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});
        router.addRoute(NetworkServiceMessage.ConnectNode.class, _ -> {});
        router.addRoute(NetworkServiceMessage.DisconnectNode.class, _ -> {});
        router.addRoute(ClusterStateNotification.class, notification -> {
            sleepBriefly(deliveryDelayMillis);
            onDelivery.get().run();
            notifications.add(notification);
        });
        var observer = TopologyObserver.topologyObserver(fiveCoreConfig(), router, source, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();

        observer.installVoterConfiguration(FIVE_VOTERS);
        source.show(Set.of(SELF, A, B, C, D));
        observer.start().await();
        awaitTrue(() -> observer.inQuorum().getAsBoolean(), "control: five voters in the view establish quorum");
        awaitNotification(ClusterStateNotification.State.ACTIVE, 1, "control: the ACTIVE notification of the established quorum is delivered");
        return observer;
    }

    @Test
    void twoVotersPlusAnObserver_areNotAQuorumOfFive() {
        var observer = startedObserverWithFiveVotersAndAFullView();

        source.show(Set.of(SELF, A, OBSERVER));

        awaitTrue(() -> !observer.inQuorum().getAsBoolean(), "3 members in the view but only 2 are installed voters: quorum is lost");
        awaitNotification(ClusterStateNotification.State.PASSIVE, 2, "the loss is published as PASSIVE");
        observer.stop().await();
    }

    @Test
    void twoVotersPlusAnObserver_areNotAQuorumOfFive_whenTheRouterDeliversLate() {
        var observer = startedObserverWithFiveVotersAndAFullView(300L);

        source.show(Set.of(SELF, A, OBSERVER));

        awaitTrue(() -> !observer.inQuorum().getAsBoolean(), "the bit flips before the notification is delivered");
        awaitNotification(ClusterStateNotification.State.PASSIVE, 2, "the late delivery still publishes PASSIVE");
        observer.stop().await();
    }

    @Test
    void threeVoters_areAQuorumOfFive_evenWithAnObserverPresent() {
        var observer = startedObserverWithFiveVotersAndAFullView();

        source.show(Set.of(SELF, A, B, OBSERVER));
        awaitTicks(8);

        assertThat(observer.inQuorum().getAsBoolean()).as("3 installed voters in the view: quorum holds").isTrue();
        assertThat(notifications).extracting(ClusterStateNotification::state).containsExactly(ClusterStateNotification.State.ACTIVE);
        observer.stop().await();
    }

    @Test
    void allFiveVotersOnDuty_butOnlyTwoHealthy_areNotAQuorum() {
        var observer = startedObserverWithFiveVotersAndAFullView();

        source.show(Set.of(SELF, A, B, C, D), 2);

        awaitTrue(() -> !observer.inQuorum().getAsBoolean(), "the view's healthy count still bounds the quorum: neither number may inflate it");
        awaitNotification(ClusterStateNotification.State.PASSIVE, 2, "the loss is published as PASSIVE");
        observer.stop().await();
    }

    /// #4798: the view keeps a peer this node cannot reach, because its member state waits for a second accuser.
    @Test
    void votersThisNodeCannotReach_areNotCounted_thoughTheViewKeepsThem() {
        var observer = startedObserverWithFiveVotersAndAFullView();

        observer.setUnreachableForMe(Set.of(A, B)::contains);
        awaitTicks(8);
        assertThat(observer.inQuorum().getAsBoolean()).as("three of five voters left: quorum holds").isTrue();

        observer.setUnreachableForMe(Set.of(A, B, C)::contains);
        observer.reevaluateQuorumPresence();
        assertThat(observer.inQuorum().getAsBoolean()).as("two of five voters left").isFalse();
        awaitNotification(ClusterStateNotification.State.PASSIVE, 2, "the loss is published as PASSIVE");
        observer.stop().await();
    }

    /// #4798: the SWIM thread and the reconcile tick both evaluate. The loss happens, and a second thread evaluates it, after the
    /// first one has read the full view and before it decides. Without the lock in `nextQuorumEdge` the first one latches its old
    /// answer over the loss and publishes a second ACTIVE.
    @Test
    void majorityReadBeforeALoss_isNotPublishedAfterIt() {
        var observer = startedObserverWithFiveVotersAndAFullView();

        source.afterNextRead(() -> loseThreeVotersAndEvaluateElsewhere(observer));
        observer.reevaluateQuorumPresence();

        awaitNotification(ClusterStateNotification.State.PASSIVE, 2, "the loss is published as PASSIVE");
        awaitTicks(8);
        assertThat(notifications).extracting(ClusterStateNotification::state)
                                 .containsExactly(ClusterStateNotification.State.ACTIVE, ClusterStateNotification.State.PASSIVE);
        observer.stop().await();
    }

    /// #4798: a listener may wait for a thread that asks for the quorum itself. Routing under `lifecycleLock` would make that
    /// thread wait for the listener and the listener for it.
    @Test
    void listenerWaitingForAnotherThreadThatEvaluatesTheQuorum_doesNotHang() {
        var observer = startedObserverWithFiveVotersAndAFullView();
        var otherThreadFinished = new CopyOnWriteArrayList<Boolean>();

        onDelivery.set(() -> otherThreadFinished.add(evaluatedElsewhereWithin3s(observer)));
        source.show(Set.of(SELF, A));
        observer.reevaluateQuorumPresence();

        awaitTrue(() -> !otherThreadFinished.isEmpty(), "the listener returns");
        assertThat(otherThreadFinished).as("the other thread evaluated the quorum while the listener waited").containsExactly(true);
        observer.stop().await();
    }

    private static boolean evaluatedElsewhereWithin3s(TopologyObserver observer) {
        var evaluated = new CountDownLatch(1);

        Thread.ofVirtual().start(() -> evaluateThenCountDown(observer, evaluated));
        try {
            return evaluated.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void evaluateThenCountDown(TopologyObserver observer, CountDownLatch evaluated) {
        observer.reevaluateQuorumPresence();
        evaluated.countDown();
    }

    /// The bounded wait lets the other evaluation finish where nothing holds it back; under the lock it waits for this reader.
    private void loseThreeVotersAndEvaluateElsewhere(TopologyObserver observer) {
        source.show(Set.of(SELF, A));
        Thread.ofVirtual().start(observer::reevaluateQuorumPresence);
        sleepBriefly(300);
    }

    private static void awaitTrue(BooleanSupplier condition, String description) {
        var deadline = System.nanoTime() + timeSpan(3).seconds().nanos();

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            sleepBriefly(10);
        }
        assertThat(condition.getAsBoolean()).as(description).isTrue();
    }

    /// The notification is routed after the quorum bit flips, so a test that reads the bit must wait for the notification itself
    /// before asserting on it: `count` notifications have arrived and the last one has state `expected`.
    private void awaitNotification(ClusterStateNotification.State expected, int count, String description) {
        awaitTrue(() -> notifications.size() >= count && notifications.getLast().state() == expected, description);
    }

    private static void awaitTicks(int ticks) {
        sleepBriefly(50L * ticks);
    }

    private static void sleepBriefly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
