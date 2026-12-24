// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.RepositoryType;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.SlicePair;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.SliceCodec;

import io.micrometer.core.instrument.Counter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;

/// #4049: quorum is lost a second time while every node still registers its slice again after the first loss. After the last return each node
/// lists the slice ACTIVE and must answer for it with its own instance.
///
/// The gate holds the reactivation in the bridge registration, the call of [Slice#codec] made there, so the second loss always lands inside it.
@PortBudget
class EmberQuorumFlapServesAgainTest {
    private static final int CORES = 3;
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan CALL_BOUND = TimeSpan.timeSpan(10).seconds();
    private static final long STATE_BOUND_MS = 60_000L;
    private static final long GATE_BOUND_MS = 4 * STATE_BOUND_MS;
    private static final String REGISTERING_THREAD = "local-op-REGISTER_BRIDGE";
    private static final Artifact SLICE = Artifact.artifact("org.example:quorum-flap-slice:1.0.0").unwrap();
    private static final MethodName ANSWER = MethodName.methodName("answer").unwrap();
    private static final TypeToken<String> TEXT = new TypeToken<>() {};
    private static final AtomicInteger HELD = new AtomicInteger();
    private static volatile CountDownLatch gate = new CountDownLatch(0);

    @TempDir
    Path repository;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        gate.countDown();

        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    static Promise<Slice> answering() {
        return SliceMethod.sliceMethod(ANSWER, (String _) -> Promise.success("served"), TEXT, TEXT)
                          .<Slice> map(FlapSlice::new)
                          .async();
    }

    private record FlapSlice(SliceMethod<String, String> method) implements Slice {
        @Override
        public List<SliceMethod<?, ?>> methods() {
            return List.of(method);
        }

        @Override
        public SliceCodec codec(SliceCodec parent) {
            passGate();

            return Slice.super.codec(parent);
        }
    }

    private static void passGate() {
        var closed = gate;

        if (closed.getCount() == 0L || !Thread.currentThread().getName().startsWith(REGISTERING_THREAD)) {
            return;
        }

        HELD.incrementAndGet();
        try {
            closed.await(GATE_BOUND_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @Timeout(600)
    void secondLoss_whileTheSlicesRegisterAgain_everyNodeAnswersAfterTheReturn() throws IOException {
        startWithTheSlice();
        var nodes = List.copyOf(cluster.allNodes());

        HELD.set(0);
        gate = new CountDownLatch(1);
        loseQuorum(nodes);
        awaitUntil(() -> nodes.stream().noneMatch(EmberQuorumFlapServesAgainTest::serves), STATE_BOUND_MS, "a node without quorum serves nothing");
        returnQuorum(nodes);
        awaitUntil(() -> HELD.get() == CORES, STATE_BOUND_MS, "every node registers the slice again");

        loseQuorum(nodes);
        assertThat(HELD.get()).as("the second loss lands inside the held registrations").isEqualTo(CORES);
        returnQuorum(nodes);
        gate.countDown();

        awaitUntil(() -> activeRows() == CORES, STATE_BOUND_MS, "the slice is listed ACTIVE on every node");
        assertEveryNodeAnswers(nodes);
        assertThat(ids(cluster.allNodes())).as("the same nodes run: none drained").isEqualTo(ids(nodes));
    }

    private void assertEveryNodeAnswers(List<AetherNode> nodes) {
        var deadline = System.currentTimeMillis() + STATE_BOUND_MS;

        while (!nodes.stream().allMatch(node -> "served".equals(call(node))) && System.currentTimeMillis() < deadline) {
            StreamTripwireSupport.sleepQuietly(200L);
        }
        assertThat(nodes).as("every node listed ACTIVE answers with its own instance: %s%n%s", nodes.stream().map(this::described).toList(), clusterView())
                         .allMatch(node -> "served".equals(call(node)));
    }

    /// The answer of a node, what its machine holds for the slice, and what the leader holds for the node.
    private String described(AetherNode node) {
        return "\n" + node.self() + " call=" + call(node) + " local=" + serves(node) + " held=" + HELD.get() + " record="
               + node.deploymentWiring().system().map(system -> String.valueOf(system.nodeInterpreter().model().instances().get(SLICE))).or("no system")
               + " leaderView=" + leaderView(node.self());
    }

    /// Every node that runs and every row of the slice on the leader: a node provisioned during a loss can hold an instance too.
    private String clusterView() {
        return "running=" + ids(cluster.allNodes()) + " rows=" + cluster.currentLeader().flatMap(cluster::getNode).map(leader -> String.valueOf(leader.deploymentMap().byArtifact(SLICE))).or("no leader");
    }

    /// The goal, the committed row and the departure record of a node, as the leader sees them.
    private String leaderView(NodeId node) {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .map(leader -> leader.self() + ": " + leader.deploymentWiring().system().map(system -> seen(system.clusterInterpreter().state(), node)).or("no system"))
                      .or("no leader");
    }

    private static String seen(ClusterState state, NodeId node) {
        return state instanceof ClusterState.Active active
               ? seen(active.model(), SlicePair.slicePair(node, SLICE))
               : "not active: " + state.getClass().getSimpleName();
    }

    private static String seen(ClusterModel model, SlicePair pair) {
        return "goal=" + model.desired(pair) + " pendingGoal=" + model.hasPendingGoal(pair) + " row=" + model.observed(pair) + " departure=" + model.record(pair.node());
    }

    private void startWithTheSlice() throws IOException {
        WorkerConsumerSlice.stageJar(repository, SLICE, QuorumFlapFactory.class.getName());
        cluster = EmberTestPorts.startedCluster(PORTS, this::stagedCluster, START_BOUND);
        awaitUntil(() -> cluster.currentLeader().isPresent(), STATE_BOUND_MS, "a leader");

        var applied = StreamTripwireSupport.post(cluster.getLeaderManagementPort().unwrap(), "/api/v1/blueprints", "application/toml", """
            id = "org.example:quorum-flap-app:1.0.0"
            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(SLICE.asString(), CORES));

        assertThat(applied.acked()).as("the blueprint is applied: %s", applied).isTrue();
        awaitUntil(() -> activeRows() == CORES, STATE_BOUND_MS, "the slice is ACTIVE on every node");
        awaitUntil(() -> cluster.allNodes().stream().allMatch(node -> "served".equals(call(node))), STATE_BOUND_MS, "every node answers before the loss");
    }

    private EmberCluster stagedCluster(int basePort) {
        var created = EmberCluster.emberCluster(CORES, basePort, basePort + MGMT_OFFSET, basePort + APP_OFFSET, "t4049q");

        assertThat(created.withSliceRepositories(List.of(RepositoryType.Staged.staged(repository, Set.of(SLICE)))).isSuccess()).isTrue();

        return created;
    }

    /// Every node goes silent at once. A node that finds itself isolated reports the loss in about 6 s; one that keeps a peer SUSPECT reports it
    /// only when the split timeout (15 s) evicts the peer, 16 to 18 s in all, so such a loss can also start the split drain. The same setting
    /// drives both, so a longer split timeout only makes that loss longer. A node that has not readmitted its peers yet notices a new loss much
    /// later, so the views are complete first.
    private static void loseQuorum(List<AetherNode> nodes) {
        awaitUntil(() -> nodes.stream().allMatch(EmberQuorumFlapServesAgainTest::seesEveryNode), STATE_BOUND_MS, "every node sees the others before the loss");
        var before = nodes.stream().map(EmberQuorumFlapServesAgainTest::losses).toList();

        nodes.forEach(node -> node.blackhole(true));
        awaitUntil(() -> IntStream.range(0, CORES).allMatch(i -> losses(nodes.get(i)) > before.get(i)), STATE_BOUND_MS, "the loss reaches every node");
    }

    private static void returnQuorum(List<AetherNode> nodes) {
        nodes.forEach(node -> node.blackhole(false));
        awaitUntil(() -> nodes.stream().allMatch(EmberQuorumFlapServesAgainTest::isActive), STATE_BOUND_MS, "quorum returns on every node");
    }

    private static boolean seesEveryNode(AetherNode node) {
        return node.connectedNodeCount() == CORES - 1 && node.membershipFsm().coreCountedMembers().size() == CORES;
    }

    private static double losses(AetherNode node) {
        return node.deploymentWiring()
                   .meters()
                   .find("aether_deployment_fsm_inputs_total")
                   .tags("fsm", "node", "input", "QuorumDisappeared", "result", "applied")
                   .counters()
                   .stream()
                   .mapToDouble(Counter::count)
                   .sum();
    }

    private static boolean isActive(AetherNode node) {
        return node.deploymentWiring()
                   .system()
                   .map(system -> system.nodeInterpreter().model().active())
                   .or(false);
    }

    private static boolean serves(AetherNode node) {
        return node.invocationHandler().localSlice(SLICE).isPresent();
    }

    private static String call(AetherNode node) {
        return node.sliceInvoker().invokeLocal(SLICE, ANSWER, "who", TEXT).await(CALL_BOUND).fold(cause -> "failed: " + cause.message(), answer -> answer);
    }

    private long activeRows() {
        return cluster.currentLeader().isPresent()
               ? leader().deploymentMap().byArtifact(SLICE).values().stream().filter(state -> state == SliceState.ACTIVE).count()
               : 0L;
    }

    private AetherNode leader() {
        return cluster.currentLeader().flatMap(cluster::getNode).unwrap();
    }

    private static List<NodeId> ids(List<AetherNode> nodes) {
        return nodes.stream().map(node -> node.self()).toList();
    }
}
