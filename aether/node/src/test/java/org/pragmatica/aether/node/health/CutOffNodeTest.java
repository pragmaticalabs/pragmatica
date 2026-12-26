// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.assembly.MembershipAssembly;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.GossipEncryptor;
import org.pragmatica.swim.SwimManualNetwork;
import org.pragmatica.swim.SwimMessage;
import org.pragmatica.swim.SwimObservation;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.swim.SwimTransport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.MembershipConfig.membershipConfig;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4798: what a node that is cut off decides about ITSELF, through the production wiring of the node: the real SWIM protocol
/// behind [CoreSwimHealthDetector], [MembershipAssembly#bindQuorumPresence] into the real [TopologyObserver], and the
/// quorum-loss drain with [AetherNode#buildQuorumCoConfirmation]. SWIM and the drain run on simulated time.
///
/// The observer's own reconcile tick is set to an hour and its membership view never changes, so the ONLY thing that can
/// move its answer is the "cannot reach it myself" rule and the trigger that comes with it.
class CutOffNodeTest {
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final long STEP = 50;
    private static final long SUSPICION_FLOOR = 3_000;
    private static final long SPLIT_TIMEOUT = membershipConfig().splitTimeout().millis();
    private static final long SUSPECT_WINDOW = 10_000;
    private static final int NOT_YET = -1;

    private Scene scene;

    @AfterEach
    void stopObserver() {
        scene.observer.stop().await();
    }

    /// Without the time trigger the majority would be kept until the next reconcile tick, here an hour away.
    @ParameterizedTest
    @ValueSource(ints = {3, 5})
    void linksLost_majorityIsLostWhenTheSuspicionIs3sOld_withoutAnyOtherEvent(int size) {
        scene = settledScene(size, true);
        scene.loseOwnLinks();

        var lostAt = scene.runUntil(() -> !scene.hasQuorum(), 10_000);
        var decidingSuspicion = scene.suspectedAt.values().stream().sorted().skip(size - size / 2 - 1).findFirst().orElseThrow();

        assertThat(lostAt - decidingSuspicion).as("age of the suspicion that takes the majority away")
                                              .isBetween(SUSPICION_FLOOR, SUSPICION_FLOOR + PERIOD + STEP);
        assertThat(scene.statesOfPeers()).as("no verdict about anybody: the node only stops counting").containsOnly("SUSPECT");
    }

    /// The transport hint is left standing on purpose: the ack alone must end it.
    @ParameterizedTest
    @ValueSource(ints = {3, 5})
    void ackAfterTheCut_votersCountAgain(int size) {
        scene = settledScene(size, true);
        scene.loseOwnLinks();
        assertThat(scene.runUntil(() -> !scene.hasQuorum(), 10_000)).as("arming: the majority is lost").isNotEqualTo(NOT_YET);

        scene.network.healAll();

        assertThat(scene.runUntil(scene::hasQuorum, 10_000)).as("the majority comes back with the acks").isNotEqualTo(NOT_YET);
        scene.runUntil(() -> false, 5_000);
        assertThat(scene.hasQuorum()).as("and stays").isTrue();
        assertThat(scene.peers()).as("nobody stays set aside").noneMatch(scene.detector::isUnreachableForMe);
        assertThat(scene.setAsideWhileAlive).as("an ack ends it at once, not at the next tick").isEmpty();
    }

    /// Only the SWIM port is blocked: the transport has no complaint, so a failed probe alone sets nobody aside.
    @Test
    void onlySwimBlocked_nobodyIsSetAside_andTheNodeKeepsRunning() {
        scene = settledScene(3, true);
        scene.network.silence(wire(0));

        var setAsideAt = scene.runUntil(() -> scene.peers().stream().anyMatch(scene.detector::isUnreachableForMe), 20_000);

        assertThat(scene.suspectedAt.keySet()).as("arming: every peer is suspected").containsAll(scene.peers());
        assertThat(setAsideAt).as("nobody is set aside without a transport hint").isEqualTo(NOT_YET);
        assertThat(scene.hasQuorum()).isTrue();
        assertThat(scene.drains).as("the drain is held while SWIM still calls the peers alive").isEmpty();
    }

    /// 0: links lost at the cut. 8 and 13: the links stay open but silent, and the transport gives them up that late.
    @ParameterizedTest
    @ValueSource(ints = {0, 8, 13})
    void cutOffNode_drains15sAfterItFellBelowTheMajority(int hintAfterSeconds) {
        scene = settledScene(3, true);
        scene.cutAndReportAfter(hintAfterSeconds * 1_000L);

        assertThat(scene.runUntil(() -> !scene.drains.isEmpty(), 30_000)).as("the drain fires").isNotEqualTo(NOT_YET);

        var belowSince = scene.suspectedAt.values().stream().sorted().skip(1).findFirst().orElseThrow();
        var firedAt = scene.drains.getFirst();

        System.out.printf("CUT-OFF hint=%ds: below majority at %d ms, drain at %d ms after the cut%n",
                          hintAfterSeconds, belowSince - scene.cutAt, firedAt - scene.cutAt);
        assertThat(firedAt - belowSince).as("one split timeout, plus at most one re-check")
                                        .isBetween(SPLIT_TIMEOUT, SPLIT_TIMEOUT + 1_000 + STEP);
    }

    /// The guard that keeps the leader from deleting a live node reads the same SWIM health. One node's own trouble must
    /// not lift it, so its answer stays "alive" for a peer that only this node cannot reach.
    @Test
    void peerOnlyThisNodeCannotReach_isStillAliveForTheDeleteGuard() {
        scene = settledScene(3, true);
        scene.loseOwnLinks();
        scene.runUntil(() -> !scene.hasQuorum(), 10_000);

        var liveness = TopologyAssembly.drainGraceLiveness(TopologyAssembly.fsmBacked(() -> scene.fsm),
                                                           () -> scene.fsm,
                                                           Option::none,
                                                           3,
                                                           () -> scene.detector,
                                                           _ -> false,
                                                           () -> null,
                                                           Set::of);

        assertThat(scene.peers()).as("arming: this node cannot reach them").allMatch(scene.detector::isUnreachableForMe);
        assertThat(scene.peers()).as("the delete guard still sees them alive").allMatch(liveness.swimAlive());
    }

    @Test
    void noVoterConfigurationInstalled_theCutChangesNothing() {
        scene = settledScene(3, false);
        scene.loseOwnLinks();

        var allSetAsideAt = scene.runUntil(() -> scene.peers().stream().allMatch(scene.detector::isUnreachableForMe), 10_000);

        assertThat(allSetAsideAt).as("arming: every peer is out of reach").isNotEqualTo(NOT_YET);
        assertThat(scene.hasQuorum()).as("the view's count stands").isTrue();
    }

    private static Scene settledScene(int size, boolean votersInstalled) {
        var scene = new Scene(size, votersInstalled);

        scene.network.run(2 * size * PERIOD + 2_000);
        scene.suspectedAt.clear();
        assertThat(scene.statesOfPeers()).as("arming: a settled cluster").containsOnly("ALIVE");
        assertThat(scene.hasQuorum()).as("arming: the majority is there").isTrue();
        assertThat(scene.quorumLoss.isArmed()).as("arming: the drain is armed").isTrue();

        return scene;
    }

    /// Node 0 with its real parts, and `size - 1` plain SWIM peers on the same simulated wire.
    private static final class Scene {
        private final SwimManualNetwork network = new SwimManualNetwork();
        private final Map<NodeId, Long> suspectedAt = new HashMap<>();
        private final List<NodeId> setAsideWhileAlive = new ArrayList<>();
        private final List<Long> drains = new ArrayList<>();
        private final List<ManualTask> tasks = new ArrayList<>();
        private final int size;
        private final SwimProtocol swim;
        private final CoreSwimHealthDetector detector;
        private final TopologyObserver observer;
        private final MembershipFsm fsm;
        private final QuorumLossDetector quorumLoss;
        private long cutAt;

        Scene(int size, boolean votersInstalled) {
            this.size = size;
            var nodes = IntStream.range(0, size).mapToObj(this::startNode).toList();

            swim = nodes.getFirst();
            detector = runningDetector(swim);
            observer = startedObserver(size, votersInstalled);
            fsm = MembershipFsm.membershipFsm(FsmObserver.noop(), network::passedMs, Long.MAX_VALUE);
            quorumLoss = QuorumLossDetector.quorumLossDetector(membershipConfig(),
                                                               () -> size,
                                                               () -> fsm.strictCoreMembers().size(),
                                                               () -> network.passedMs() * 1_000_000,
                                                               this::schedule);
            fsm.seed(voters(size));
            quorumLoss.setQuorumLossListener(_ -> drains.add(network.passedMs()));
            quorumLoss.setCoConfirmationSupplier(() -> AetherNode.buildQuorumCoConfirmation(fsm,
                                                                                            detector::healthOf,
                                                                                            detector::isUnreachableForMe,
                                                                                            voters(size)));
            quorumLoss.reevaluate();
            detector.addObservationListener(this::onObservation);
            MembershipAssembly.bindQuorumPresence(detector, observer);
        }

        private SwimProtocol startNode(int index) {
            var ports = new HashMap<NodeId, Integer>();

            IntStream.range(0, size).filter(i -> i != index).forEach(i -> ports.put(id(i), wire(i)));

            return network.node(id(index), wire(index), 1, SUSPECT_WINDOW, index * PERIOD / size, ports);
        }

        private void onObservation(SwimObservation observation) {
            if (observation instanceof SwimObservation.SuspectObserved suspect) {
                suspectedAt.putIfAbsent(suspect.peer(), network.passedMs());
            }

            MembershipAssembly.routeSwimEdgeToMembershipFsm(observation, fsm);
            quorumLoss.reevaluate();
        }

        private ScheduledFuture<?> schedule(Runnable action, TimeSpan delay) {
            var task = new ManualTask(action, network.passedMs() + delay.millis());

            tasks.add(task);

            return task;
        }

        void loseOwnLinks() {
            cutAndReportAfter(0);
        }

        void cutAndReportAfter(long hintAfterMs) {
            cutAt = network.passedMs();

            if (hintAfterMs > 0) {
                network.silence(wire(0));
                runUntil(() -> false, hintAfterMs);
            }

            IntStream.range(1, size).forEach(i -> network.cut(wire(0), wire(i)));
            peers().forEach(peer -> SwimManualNetwork.reportLinkLost(swim, peer));
        }

        /// The simulated time at which `condition` first holds, or [#NOT_YET] after `limitMs`.
        long runUntil(BooleanSupplier condition, long limitMs) {
            for (long passed = 0; passed < limitMs; passed += STEP) {
                network.run(STEP);
                List.copyOf(tasks).forEach(task -> task.runIfDue(network.passedMs()));
                peers().stream()
                       .filter(peer -> "ALIVE".equals(SwimManualNetwork.stateOf(swim, peer)))
                       .filter(detector::isUnreachableForMe)
                       .forEach(setAsideWhileAlive::add);

                if (condition.getAsBoolean()) {
                    return network.passedMs();
                }
            }

            return NOT_YET;
        }

        boolean hasQuorum() {
            return observer.inQuorum().getAsBoolean();
        }

        List<NodeId> peers() {
            return IntStream.range(1, size).mapToObj(CutOffNodeTest::id).toList();
        }

        List<String> statesOfPeers() {
            return peers().stream().map(peer -> SwimManualNetwork.stateOf(swim, peer)).toList();
        }
    }

    private static CoreSwimHealthDetector runningDetector(SwimProtocol swim) {
        var topology = new TopologyConfig(id(0), 1, timeSpan(1).hours(), timeSpan(10).seconds(), List.of(info(0)));
        var detector = CoreSwimHealthDetector.coreSwimHealthDetector(MessageRouter.mutable(),
                                                                     topology,
                                                                     Mockito.mock(Serializer.class),
                                                                     Mockito.mock(Deserializer.class),
                                                                     () -> Epoch.epoch(0L, 7L, 3L),
                                                                     () -> false,
                                                                     PeerObservationStore.peerObservationStore());
        var context = detector.contextForTest();

        context.dispatch(new SwimHealthEvents.StartRequested());
        context.dispatch(new SwimHealthEvents.ProtocolReady(swim, new NoTransport(), GossipEncryptor.none()));

        return detector;
    }

    private static TopologyObserver startedObserver(int size, boolean votersInstalled) {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});
        router.addRoute(NetworkServiceMessage.ConnectNode.class, _ -> {});
        router.addRoute(NetworkServiceMessage.DisconnectNode.class, _ -> {});
        router.addRoute(ClusterStateNotification.class, _ -> {});

        var config = new TopologyConfig(id(0),
                                        size,
                                        timeSpan(1).hours(),
                                        timeSpan(10).seconds(),
                                        IntStream.range(0, size).mapToObj(CutOffNodeTest::info).toList());
        var observer = TopologyObserver.topologyObserver(config,
                                                         router,
                                                         new FixedView(voters(size)),
                                                         TopologyObserver.NEVER_DECOMMISSIONED,
                                                         router)
                                       .unwrap();

        if (votersInstalled) {
            observer.installVoterConfiguration(new VoterConfiguration(0, new ClusterConfig(List.copyOf(voters(size)))));
        }

        observer.start().await();

        return observer;
    }

    private static Set<NodeId> voters(int size) {
        return Set.copyOf(IntStream.range(0, size).mapToObj(CutOffNodeTest::id).toList());
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }

    /// The node's number on the simulated wire; no socket is ever bound.
    private static int wire(int index) {
        return index + 1;
    }

    private static NodeInfo info(int index) {
        return NodeInfo.nodeInfo(id(index), NodeAddress.nodeAddress("127.0.0.1", 9_001 + index).unwrap());
    }

    /// The membership view of a cut-off node: every member still counts, because a suspicion is no verdict.
    private record FixedView(Set<NodeId> members) implements MembershipView, GenerationSnapshotSource {
        @Override public Set<NodeId> coreMemberIds() { return members; }

        @Override public Set<NodeId> onDutyMemberIds() { return members; }

        @Override public int healthyOnDutyCount() { return members.size(); }

        @Override public int desiredCoreSize() { return members.size(); }

        @Override public Option<MembershipView> currentMembershipView() { return Option.some(this); }

        @Override public long observedRabiaTerm() { return 0L; }
    }

    private static final class NoTransport implements SwimTransport {
        @Override public Promise<Unit> send(InetSocketAddress target, SwimMessage message) { return Promise.unitPromise(); }

        @Override public Promise<Unit> start(int port, SwimMessageHandler handler) { return Promise.unitPromise(); }

        @Override public Promise<Unit> stop() { return Promise.unitPromise(); }
    }

    /// Runs once, when the simulated time has reached `dueMs`, unless it was cancelled before.
    private static final class ManualTask extends FutureTask<Unit> implements ScheduledFuture<Unit> {
        private final long dueMs;

        ManualTask(Runnable action, long dueMs) {
            super(action, Unit.unit());
            this.dueMs = dueMs;
        }

        void runIfDue(long nowMs) {
            if (nowMs >= dueMs) {
                run();
            }
        }

        @Override public long getDelay(TimeUnit unit) { return 0; }

        @Override public int compareTo(Delayed other) { return 0; }
    }
}
