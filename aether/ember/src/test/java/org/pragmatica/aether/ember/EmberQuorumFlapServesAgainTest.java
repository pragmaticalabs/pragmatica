// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.RepositoryType;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.Liveness;
import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.cluster.fsm2.SlicePair;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.deployment.Fsm2System;
import org.pragmatica.aether.node.deployment.SeamPoller;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.leader.fsm.LeaderElectionDefaults;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.SliceCodec;

import io.micrometer.core.instrument.Counter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;

/// #4049: quorum is lost a second time while the nodes still register their slices again after the first loss. After the last return a
/// node serves the slice again, and calls from a node that serves it succeed. Two stronger claims do not hold yet and are disabled beside it: that every
/// node serves again within a minute (#4509), and that every node notices each loss in time (#4508).
///
/// The gate holds the reactivation in the bridge registration, the call of [Slice#codec] made there, so the second cut always falls inside it.
/// After a short cut only one node has noticed the loss, and the second cut can reach another node than the first.
///
/// The cuts are short on purpose. A node that stays without a majority for the split timeout (15 s) stops itself and never returns, by design
/// (aether/docs/architecture/14-consistency-and-partitions.md), so a cluster is promised to serve again only after cuts that end before that.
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
    /// No node may stop itself in a cut. Nodes stop 17 to 18 s after the start of a cut, also when it has just ended; a cut of 10 s stopped 0 of
    /// 25 cores (aether/docs/operators/runbooks/incident-response.md). One node notices such a cut, after 5 to 7 s; the others would need 16 to
    /// 18 s, which is too close to the stop.
    private static final long CUT_MS = 10_000L;
    /// Measured on #4049 (12 flaps): calls started in the first 4 s after the return can fail or hang while the views refill, none later. The
    /// second cut waits as long: a peer seen too briefly to be admitted again is not reported lost in time (#4508).
    private static final long SETTLE_MS = 10_000L;
    private static final long SERVING_WINDOW_MS = 10_000L;
    /// Estimate, not derived: the reconcile (queued at once), its commits and the load of the slice. 125 ms were seen for a load on an idle host;
    /// the rest is room for a busy one.
    private static final long RELOAD_ESTIMATE_MS = 5_000L;
    /// How long no node may serve after [#SETTLE_MS]: a leader that changed then has to be elected and to take the cores back before it places
    /// the slice again. The sum, 18 s at the defaults Ember runs with:
    /// - election, 7 s: the grace for the KV sync (3 s), the base delay (2 s) and 1 s per rank, for the last of [#CORES] cores (rank 2). One
    ///   attempt: a failed proposal and its retry are not counted. 4.2 to 4.5 s were seen;
    /// - the leader's next sample of the core view, 5 s: a core that is not listed cannot join;
    /// - the leader's next ping, 1 s (`timeouts.cluster.pingInterval`): the answer of a listed core joins it;
    /// - [#RELOAD_ESTIMATE_MS], the only estimate.
    private static final long SERVES_AGAIN_BOUND_MS = LeaderElectionDefaults.DEFAULT_KV_SYNC_GRACE_DELAY.millis()
                                                      + LeaderElectionDefaults.DEFAULT_BASE_ELECTION_DELAY.millis()
                                                      + (CORES - 1) * LeaderElectionDefaults.DEFAULT_PER_RANK_DELAY.millis()
                                                      + SeamPoller.INTERVAL_MS
                                                      + 1_000L
                                                      + RELOAD_ESTIMATE_MS;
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
    void secondLoss_whileTheSlicesRegisterAgain_callsFromAServingNodeSucceed() throws IOException {
        startWithTheSlice();
        var nodes = List.copyOf(cluster.allNodes());

        flapTwice(nodes, EmberQuorumFlapServesAgainTest::cut);

        awaitUntil(() -> !servingNodes().isEmpty(), STATE_BOUND_MS, "a node serves the slice after the second return");
        StreamTripwireSupport.sleepQuietly(SETTLE_MS);
        awaitUntil(() -> !servingNodes().isEmpty(), SERVES_AGAIN_BOUND_MS, "a node serves the slice once the views settled");
        assertCallsKeepSucceeding();
        assertThat(servingNodes()).as("at least one instance serves: %s", clusterView()).isNotEmpty();
        assertThat(ids(cluster.allNodes())).as("no node stopped itself in a cut shorter than the split timeout").containsAll(ids(nodes));
    }

    @Test
    @Timeout(600)
    @Disabled("#4509: enable when all three nodes serve again within 60 s after the second return; today one or two can stay without an instance for about 270 s")
    void secondLoss_whileTheSlicesRegisterAgain_everyNodeServesWithinAMinute() throws IOException {
        startWithTheSlice();
        var nodes = List.copyOf(cluster.allNodes());

        flapTwice(nodes, EmberQuorumFlapServesAgainTest::cutUntilAllNotice);

        awaitUntil(() -> activeRows() == CORES, STATE_BOUND_MS, "the slice is listed ACTIVE on every node");
        assertEveryNodeAnswers(nodes);
        assertThat(ids(cluster.allNodes())).as("the same nodes run: none drained").isEqualTo(ids(nodes));
    }

    @Test
    @Timeout(600)
    @Disabled("#4508: enable when every node notices a second loss in time; today one can notice it after more than 60 s, and nodes drain meanwhile. A loss that every node notices lasts 16 to 18 s, about as long as a node waits before it stops itself, so the second return cannot be asserted as it stands")
    void secondLoss_whileTheSlicesRegisterAgain_quorumReturnsOnEveryNode() throws IOException {
        startWithTheSlice();
        var nodes = List.copyOf(cluster.allNodes());

        closeGate();
        loseQuorum(nodes);
        returnQuorum(nodes);
        awaitUntil(() -> HELD.get() == CORES, STATE_BOUND_MS, "every node registers the slice again");
        loseQuorum(nodes);
        returnQuorum(nodes);
    }

    /// #4509: a departure decided before a quorum pause can commit after the return, when the leader has activated again and taken the core back. The
    /// core is then recorded DEPARTED and its goal and routes are gone, but it runs and answers. It has to be admitted and to serve again from what
    /// the activation already knows: the leader's poller is stopped, so there is no sample after those the cores answered with.
    ///
    /// The late commit is made by hand, with the writes a departure makes, because no cut produces it on demand.
    @Test
    @Timeout(600)
    void lateDeparture_afterTheLeaderActivatedAgain_nodeServesAgainWithoutASecondSample() throws IOException {
        startWithTheSlice();
        var nodes = List.copyOf(cluster.allNodes());
        var leader = leader();
        var departed = nodes.stream().filter(node -> !node.self().equals(leader.self())).findFirst().orElseThrow();
        var pair = SlicePair.slicePair(departed.self(), SLICE);

        awaitUntil(() -> nodes.stream().allMatch(EmberQuorumFlapServesAgainTest::seesEveryNode), STATE_BOUND_MS, "every node sees the others");
        system(leader).seamPoller().stop();
        activateAgain(leader);
        var view = viewOf(leader);

        assertThat(view.countedCores()).as("the leader's FSM counts the node").contains(departed.self());
        assertThat(view.ready().or(Set.of())).as("the leader's FSM knows that the node is ready").contains(departed.self());

        var rowBefore = observed(leader, pair).unwrap();
        var record = commitDeparture(leader, departed, pair);

        awaitUntil(() -> admittedAfter(leader, departed.self(), record), STATE_BOUND_MS, "the departed node is admitted again");
        awaitUntil(() -> servesAgain(leader, departed, pair, rowBefore), STATE_BOUND_MS, "the departed node has its goal back and serves again");
        assertThat(viewOf(leader)).as("no sample reached the leader's FSM after the cores had answered").isSameAs(view);
        assertThat(ids(cluster.allNodes())).as("the same nodes run").containsAll(ids(nodes));
    }

    /// The leader's FSM ends its activation and starts another, and every other core is taken back by its answer to a ping.
    private void activateAgain(AetherNode leader) {
        var interpreter = system(leader).clusterInterpreter();
        var before = interpreter.activeIncarnation();
        var answers = applied(leader, "cluster", "CoreAnswered");

        system(leader).onLeaderChange(LeaderNotification.leaderChange(Option.none(), false));
        awaitUntil(() -> interpreter.activeIncarnation() == 0L, STATE_BOUND_MS, "the activation of the leader ends");
        system(leader).onLeaderChange(LeaderNotification.leaderChange(Option.some(leader.self()), true));
        awaitUntil(() -> interpreter.activeIncarnation() > before, STATE_BOUND_MS, "the leader is activated again");
        awaitUntil(() -> applied(leader, "cluster", "CoreAnswered") >= answers + CORES - 1 && joinedTheOthers(interpreter.state(), leader.self()),
                   STATE_BOUND_MS,
                   "the other cores are joined by their answers");
    }

    /// The view the leader's FSM holds. Each sample replaces the whole object, whichever input carries it, so the same object means no sample since.
    private static Seams viewOf(AetherNode leader) {
        var state = system(leader).clusterInterpreter().state();

        assertThat(state).as("the leader's FSM is active").isInstanceOf(ClusterState.Active.class);

        return ((ClusterState.Active) state).model().seams();
    }

    /// No other core's join is still open. The cores answer every ping, so an answer can be applied more than once and the count alone says nothing.
    private boolean joinedTheOthers(ClusterState state, NodeId self) {
        return state instanceof ClusterState.Active active
               && cluster.allNodes()
                         .stream()
                         .map(AetherNode::self)
                         .filter(node -> !node.equals(self))
                         .noneMatch(node -> Liveness.isPending(active.model(), node));
    }

    /// The writes of a departure (`DepartureFlow`): the DEPARTED record, and the removal of the goal and the routes. The observed row stays.
    private static NodeDepartureValue commitDeparture(AetherNode leader, AetherNode departed, SlicePair pair) {
        var store = leader.kvStore();
        var key = new AetherKey.NodeDepartureKey(departed.self());
        var expected = store.getTyped(key, NodeDepartureValue.class);
        var record = new NodeDepartureValue(DepartureState.DEPARTED,
                                            expected.map(NodeDepartureValue::epoch).or(0L),
                                            expected.map(NodeDepartureValue::process).or(new ProcessIncarnation(0L, departed.bootToken())),
                                            Option.some(DepartureCause.NODE_REMOVED),
                                            System.currentTimeMillis());
        var recorded = new KVCommand.Mutation<AetherKey, AetherValue>(key, expected.map(AetherValue.class::cast), Option.some(record));
        var removals = Stream.of(pair.desiredKey(), new AetherKey.NodeRoutesKey(departed.self(), SLICE))
                             .flatMap(removed -> store.getTyped(removed, AetherValue.class).map(value -> removal(removed, value)).stream())
                             .toList();
        var id = UUID.randomUUID().toString();
        var transaction = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                  id,
                                                                                  store.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap(),
                                                                                  List.of(),
                                                                                  Stream.concat(Stream.of(recorded), removals.stream()).toList());

        assertThat(removals).as("the goal is removed with the record").anyMatch(removed -> removed.key().equals(pair.desiredKey()));
        assertThat(leader.<Object> apply(List.of(transaction)).await(CALL_BOUND).unwrap()).as("the departure commits")
                                                                                         .anyMatch(result -> isAccepted(result, id));

        return record;
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> removal(AetherKey key, AetherValue value) {
        return new KVCommand.Mutation<>(key, Option.some(value), Option.none());
    }

    private static boolean isAccepted(Object result, String id) {
        return result instanceof KVCommand.TransactionResult answer && answer.transactionId().equals(id) && answer.accepted();
    }

    private static boolean admittedAfter(AetherNode leader, NodeId node, NodeDepartureValue departure) {
        return leader.kvStore()
                     .getTyped(new AetherKey.NodeDepartureKey(node), NodeDepartureValue.class)
                     .filter(record -> record.state() == DepartureState.ADMITTED && record.epoch() > departure.epoch())
                     .isPresent();
    }

    /// The goal is back, the node loaded the slice for it (a newer ACTIVE row than before the departure), and its instance answers.
    private static boolean servesAgain(AetherNode leader, AetherNode node, SlicePair pair, SliceObservedValue before) {
        var goal = leader.kvStore().getTyped(pair.desiredKey(), SliceDesiredValue.class).filter(value -> value.goal() == SliceGoal.ACTIVE);
        var row = observed(leader, pair).filter(value -> value.state() == SliceObservedState.ACTIVE && value.version() > before.version());

        return goal.isPresent() && row.isPresent() && serves(node) && "served".equals(call(node));
    }

    private static Option<SliceObservedValue> observed(AetherNode node, SlicePair pair) {
        return node.kvStore().getTyped(pair.observedKey(), SliceObservedValue.class);
    }

    private static Fsm2System system(AetherNode node) {
        return node.deploymentWiring().system().unwrap();
    }

    /// Two cuts, the second one while at least one node is held in the registration of its slice. The gate keeps it there while the views settle.
    private static void flapTwice(List<AetherNode> nodes, Consumer<List<AetherNode>> firstCut) {
        closeGate();
        firstCut.accept(nodes);
        awaitUntil(() -> HELD.get() > 0, STATE_BOUND_MS, "a node registers the slice again after the first return");
        StreamTripwireSupport.sleepQuietly(SETTLE_MS);
        cut(nodes);
        gate.countDown();
    }

    private static void closeGate() {
        HELD.set(0);
        gate = new CountDownLatch(1);
    }

    /// Every node goes silent for [#CUT_MS], and at least one has to notice the loss: without that there was no flap.
    private static void cut(List<AetherNode> nodes) {
        var before = silence(nodes);

        StreamTripwireSupport.sleepQuietly(CUT_MS);

        var noticed = IntStream.range(0, CORES).filter(i -> losses(nodes.get(i)) > before.get(i)).count();

        nodes.forEach(node -> node.blackhole(false));
        assertThat(noticed).as("nodes that noticed the loss within %d ms", CUT_MS).isPositive();
    }

    /// A first cut that every node notices, 16 to 18 s: the nodes do not stop themselves in it only because they started less than 75 s ago. After
    /// two short cuts all three nodes served again in 4 of 4 runs, so those do not show #4509.
    private static void cutUntilAllNotice(List<AetherNode> nodes) {
        loseQuorum(nodes);
        returnQuorum(nodes);
    }

    /// Typed calls through the normal endpoint selection. A node that starts or stops serving during its call is not a serving node, so its
    /// outcome does not count.
    private void assertCallsKeepSucceeding() {
        var outcomes = new ArrayList<String>();
        var deadline = System.currentTimeMillis() + SERVING_WINDOW_MS;

        while (System.currentTimeMillis() < deadline) {
            for (var node : servingNodes()) {
                var outcome = routedCall(node);

                if (serves(node)) {
                    outcomes.add(outcome);
                }
            }
            StreamTripwireSupport.sleepQuietly(100L);
        }
        assertThat(outcomes).as("calls from serving nodes: %s", clusterView()).isNotEmpty().allMatch("served"::equals);
    }

    private List<AetherNode> servingNodes() {
        return cluster.allNodes().stream().filter(EmberQuorumFlapServesAgainTest::serves).toList();
    }

    private static String routedCall(AetherNode node) {
        return node.sliceInvoker().invoke(SLICE, ANSWER, "who", TEXT).await(CALL_BOUND).fold(cause -> node.self() + " failed: " + cause.message(), answer -> answer);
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
        var before = silence(nodes);

        awaitUntil(() -> lossReachedAll(nodes, before), STATE_BOUND_MS, "the loss reaches every node");
    }

    /// Cuts every node off and returns the losses each had counted before.
    private static List<Double> silence(List<AetherNode> nodes) {
        awaitUntil(() -> nodes.stream().allMatch(EmberQuorumFlapServesAgainTest::seesEveryNode), STATE_BOUND_MS, "every node sees the others before the loss");
        var before = nodes.stream().map(EmberQuorumFlapServesAgainTest::losses).toList();

        nodes.forEach(node -> node.blackhole(true));

        return before;
    }

    private static boolean lossReachedAll(List<AetherNode> nodes, List<Double> before) {
        return IntStream.range(0, CORES).allMatch(i -> losses(nodes.get(i)) > before.get(i));
    }

    private static void returnQuorum(List<AetherNode> nodes) {
        nodes.forEach(node -> node.blackhole(false));
        awaitUntil(() -> nodes.stream().allMatch(EmberQuorumFlapServesAgainTest::isActive), STATE_BOUND_MS, "quorum returns on every node");
    }

    private static boolean seesEveryNode(AetherNode node) {
        return node.connectedNodeCount() == CORES - 1 && node.membershipFsm().coreCountedMembers().size() == CORES;
    }

    private static double losses(AetherNode node) {
        return applied(node, "node", "QuorumDisappeared");
    }

    /// How many inputs of one kind the node's `fsm` ("node" or "cluster") has applied.
    private static double applied(AetherNode node, String fsm, String input) {
        return node.deploymentWiring()
                   .meters()
                   .find("aether_deployment_fsm_inputs_total")
                   .tags("fsm", fsm, "input", input, "result", "applied")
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
