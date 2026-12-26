/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.lang.Promise;
import org.pragmatica.consensus.rabia.ConsensusMetrics;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.Server;

import java.net.SocketAddress;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pragmatica.consensus.net.WriteOutcome;

import org.pragmatica.testing.PollUntil;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// R1 — RabiaEngine Paused state and explicit reconfigure.
///
/// Implements membership-architecture-spec §4.5 / §7.3 acceptance tests:
///   * Quorum-loss transitions Active → Paused while RETAINING in-memory state
///     (currentPhase, pendingBatches, etc.).
///   * Quorum-return resumes Paused → Idle without resetting; same currentPhase carries.
///   * `reconfigure(ClusterConfig)` is the ONLY path that wipes proposal state.
///   * `isActive()` and `isPaused()` are mutually exclusive at all times.
///   * `apply()` while Paused fails with `ConsensusError.QuorumPaused` (no data loss —
///     caller may retry after resume).
class RabiaEnginePauseResumeTest {

    record TestCommand(String value) implements Command {}

    private static final org.pragmatica.serialization.SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);

    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final int CLUSTER_SIZE = 3;

    private TestTopologyManager topologyManager;
    private TestClusterNetwork network;
    private TestStateMachine stateMachine;
    private RabiaEngine<TestCommand> engine;

    @BeforeEach
    void setUp() {
        topologyManager = new TestTopologyManager(NODE_1, CLUSTER_SIZE);
        network = new TestClusterNetwork();
        stateMachine = new TestStateMachine();
        engine = new RabiaEngine<>(topologyManager, network, stateMachine, ProtocolConfig.testConfig());
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    private void activateEngine() {
        engine.clusterState(ClusterStateNotification.active());
        PollUntil.pollUntil(engine::isPendingCatchUp, syncing -> syncing, Duration.ofSeconds(5)).assertMet("engine entered Syncing");
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        PollUntil.pollUntil(engine::isActive, active -> active, Duration.ofSeconds(5)).assertMet("engine activated");
        settle();
    }

    /// #4798: two threads announce quorum edges, so an older one that passed the sequence check can be queued after a newer
    /// one. The queue order is made by hand: this thread holds the engine monitor, which queueing needs. Red when the step that
    /// runs on the apply executor does not check the sequence again.
    @Nested
    class OvertakenQuorumEdge {
        @Test
        void oldActiveQueuedAfterNewerPassive_engineStaysPaused() throws InterruptedException {
            activateEngine();
            engine.clusterState(ClusterStateNotification.passive());
            settle();
            assertThat(engine.isPaused()).as("arming: paused").isTrue();

            queueNewerFirst(ClusterStateNotification.active(), ClusterStateNotification.passive());

            assertThat(engine.isPaused()).as("the newer edge says the quorum is lost").isTrue();
        }

        @Test
        void oldPassiveQueuedAfterNewerActive_engineStaysActive() throws InterruptedException {
            activateEngine();

            queueNewerFirst(ClusterStateNotification.passive(), ClusterStateNotification.active());

            assertThat(engine.isActive()).as("the newer edge says the quorum is there").isTrue();
        }

        /// An ACTIVE stored while the engine was gated is not replayed over a loss that came after it.
        @Test
        void activeStoredWhileGated_thenLost_isNotReplayedByTheAuthorization() {
            var gated = new RabiaEngine<>(topologyManager, network, stateMachine, ProtocolConfig.testConfig(),
                                          ConsensusMetrics.noop(), true, RabiaPersistence.<TestCommand>inMemory(),
                                          timeSpan(50).millis(), _ -> {});

            gated.clusterState(ClusterStateNotification.active());
            gated.clusterState(ClusterStateNotification.passive());
            gated.authorizeActivation();
            gated.settleForTesting().await();
            assertThat(gated.isPendingCatchUp()).as("no sync round without a quorum").isFalse();

            gated.clusterState(ClusterStateNotification.active());
            gated.settleForTesting().await();
            assertThat(gated.isPendingCatchUp()).as("the next quorum starts it").isTrue();
            gated.stop().await();
        }

        private void queueNewerFirst(ClusterStateNotification older, ClusterStateNotification newer) throws InterruptedException {
            var olderCaller = new Thread(() -> engine.clusterState(older));

            synchronized (engine) {
                olderCaller.start();
                PollUntil.pollUntil(() -> waitsToQueue(olderCaller), waits -> waits, Duration.ofSeconds(5))
                         .assertMet("the older edge passed the sequence check and waits to be queued");
                engine.clusterState(newer);
            }
            olderCaller.join();
            settle();
        }

        private static boolean waitsToQueue(Thread caller) {
            var stack = caller.getStackTrace();

            return caller.getState() == Thread.State.BLOCKED && stack.length > 0 && stack[0].getMethodName().equals("safeExecute");
        }
    }

    @Nested
    class PauseResumeRetainsState {

        @Test
        void paused_onQuorumLoss_retainsState() {
            activateEngine();
            assertThat(engine.isActive()).isTrue();

            // Drive state forward: apply a Decision so currentPhase advances past ZERO.
            // We deliver the Decision as if it came from another node — engine commits it
            // and advancePhase moves currentPhase from 0 → 1.
            var batch = Batch.<TestCommand>create(SERIALIZER, List.of(new TestCommand("paused-state")));
            var decision = new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, batch);
            engine.processDecision(decision);
            settle();

            var phaseBeforePause = engine.currentPhaseForTesting();
            assertThat(phaseBeforePause).as("phase should advance past ZERO after a Decision").isNotEqualTo(Phase.ZERO);

            // Quorum loss → Paused.
            engine.clusterState(ClusterStateNotification.passive());
            settle();

            assertThat(engine.isPaused()).as("DISAPPEARED must transition to Paused").isTrue();
            assertThat(engine.isActive()).as("Paused engine must not appear active").isFalse();
            assertThat(engine.currentPhaseForTesting())
                .as("currentPhase must be retained across pause (no reset to ZERO)")
                .isEqualTo(phaseBeforePause);

            // While paused, apply a same-phase Decision — engine commits it, demonstrating
            // that committed-state can advance even during pause.
            var nextDecision = new Decision<>(NODE_3, phaseBeforePause, StateValue.V0, Batch.<TestCommand>emptyBatch());
            engine.processDecision(nextDecision);
            settle();

            var phaseDuringPause = engine.currentPhaseForTesting();
            assertThat(phaseDuringPause).as("Decision applied while Paused must advance phase").isEqualTo(phaseBeforePause.successor());

            // Quorum return → resume to Active without re-syncing. Same phase carries.
            engine.clusterState(ClusterStateNotification.active());
            settle();

            assertThat(engine.isActive()).as("ESTABLISHED after Paused must resume to Active").isTrue();
            assertThat(engine.isPaused()).isFalse();
            assertThat(engine.currentPhaseForTesting())
                .as("phase must be retained across resume (no fresh sync round)")
                .isEqualTo(phaseDuringPause);
        }

        /// #4509: what the resume logs. Red when: the commands that waited out the pause are not counted, or batches are counted instead of commands.
        @Test
        void resume_countsPendingCommandsByKind() throws InterruptedException {
            activateEngine();
            engine.apply(List.of(new TestCommand("first"), new TestCommand("second")));
            engine.apply(List.of(new TestCommand("third")));
            settle();
            engine.clusterState(ClusterStateNotification.passive());
            settle();
            assertThat(engine.isPaused()).isTrue();
            assertThat(engine.pendingCommandKinds()).isEqualTo(Map.of("TestCommand", 3L));

            engine.clusterState(ClusterStateNotification.active());
            settle();
            assertThat(engine.isActive()).isTrue();
            assertThat(engine.pendingCommandKinds()).as("counting changes nothing").isEqualTo(Map.of("TestCommand", 3L));
        }

        @Test
        void resume_doesNotTriggerSync() {
            activateEngine();
            engine.clusterState(ClusterStateNotification.passive());
            settle();
            assertThat(engine.isPaused()).isTrue();

            network.clearMessages();
            engine.clusterState(ClusterStateNotification.active());
            settle();

            // The cold-start path broadcasts a SyncRequest. Resume from Paused MUST NOT.
            var hasSyncRequest = network.getMessages().stream()
                .anyMatch(m -> m instanceof RabiaProtocolMessage.Asynchronous.SyncRequest);
            assertThat(hasSyncRequest)
                .as("Resume from Paused must not broadcast SyncRequest — state was retained")
                .isFalse();
            assertThat(engine.isActive()).isTrue();
        }
    }

    @Nested
    class ReconfigurePreservesState {

        @Test
        void reconfigure_rejectsUnadmittedVoters_preservingState() {
            activateEngine();

            // Advance state.
            var decision = new Decision<>(NODE_2, Phase.ZERO, StateValue.V1,
                                          Batch.<TestCommand>create(SERIALIZER, List.of(new TestCommand("pre-reconfigure"))));
            engine.processDecision(decision);
            settle();
            assertThat(engine.currentPhaseForTesting()).isNotEqualTo(Phase.ZERO);

            var newConfig = ClusterConfig.clusterConfig(List.of(NODE_1, NODE_2, NODE_3,
                                                                nodeId("node-4").unwrap(),
                                                                nodeId("node-5").unwrap())).unwrap();
            var phaseBefore = engine.currentPhaseForTesting();
            var reconfigureResult = engine.reconfigure(newConfig).await();
            assertThat(reconfigureResult.isFailure()).isTrue();
            reconfigureResult.onFailure(cause -> assertThat(cause).isEqualTo(ReconfigurationError.UNKNOWN_VOTER));
            assertThat(engine.currentPhaseForTesting()).isEqualTo(phaseBefore);
            assertThat(engine.isActive()).isTrue();
            assertThat(engine.voterConfiguration().unwrap().epoch()).isZero();
        }

        @Test
        void reconfigure_sameMembership_isNoOp() {
            var sameMembers = ClusterConfig.clusterConfig(List.of(NODE_1, NODE_2, NODE_3)).unwrap();
            activateEngine();

            // Advance state under same config.
            var decision = new Decision<>(NODE_2, Phase.ZERO, StateValue.V1,
                                          Batch.<TestCommand>create(SERIALIZER, List.of(new TestCommand("under-same-config"))));
            engine.processDecision(decision);
            settle();
            var phaseAfterDecision = engine.currentPhaseForTesting();
            assertThat(phaseAfterDecision).isNotEqualTo(Phase.ZERO);

            // Replay same membership — must NOT wipe state.
            var second = engine.reconfigure(sameMembers).await();
            settle();
            assertThat(second.isSuccess()).isTrue();
            assertThat(engine.currentPhaseForTesting())
                .as("reconfigure with identical membership must not reset phase")
                .isEqualTo(phaseAfterDecision);
            assertThat(engine.isActive())
                .as("no-op reconfigure must not transition out of Active")
                .isTrue();
        }

        @Test
        void clusterConfig_rejectsEmptyMembership() {
            var result = ClusterConfig.clusterConfig(List.of());
            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause ->
                assertThat(cause).isEqualTo(ClusterConfig.ClusterConfigError.EMPTY_MEMBERSHIP)
            );
        }

        @Test
        void clusterConfig_rejectsDuplicateMembers() {
            var result = ClusterConfig.clusterConfig(List.of(NODE_1, NODE_1, NODE_2));
            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause ->
                assertThat(cause).isEqualTo(ClusterConfig.ClusterConfigError.DUPLICATE_MEMBERS)
            );
        }
    }

    @Nested
    class StateInvariants {

        @Test
        void isActive_isPaused_areMutuallyExclusive() {
            // Stopped: neither.
            assertThat(engine.isActive()).isFalse();
            assertThat(engine.isPaused()).isFalse();

            // Active.
            activateEngine();
            assertThat(engine.isActive()).isTrue();
            assertThat(engine.isPaused()).isFalse();

            // Paused.
            engine.clusterState(ClusterStateNotification.passive());
            settle();
            assertThat(engine.isActive()).isFalse();
            assertThat(engine.isPaused()).isTrue();

            // Resumed → Active.
            engine.clusterState(ClusterStateNotification.active());
            settle();
            assertThat(engine.isActive()).isTrue();
            assertThat(engine.isPaused()).isFalse();
        }

        @Test
        void pausedEngine_rejectsNewProposals_withoutDataLoss() {
            // Spec §4.5: "Paused state refuses new propose() calls (returns Result.failure(NotInQuorum))".
            // Implementation maps this to ConsensusError.QuorumPaused. Existing pendingBatches and
            // correlationMap are NOT touched — caller's prior submissions remain queued for the
            // resume, and the rejection itself carries no data (the new submission never enters
            // the protocol).
            activateEngine();

            engine.clusterState(ClusterStateNotification.passive());
            settle();
            assertThat(engine.isPaused()).isTrue();

            var pendingBefore = engine.pendingBatchCountForTesting();

            var result = engine.apply(List.of(new TestCommand("rejected"))).await();

            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause ->
                assertThat(cause)
                    .as("Paused engine must reject submissions with QuorumPaused, not NodeInactive")
                    .isInstanceOf(ConsensusError.QuorumPaused.class)
            );
            assertThat(engine.pendingBatchCountForTesting())
                .as("Rejected submission must not affect existing pendingBatches")
                .isEqualTo(pendingBefore);
            assertThat(engine.isPaused())
                .as("Engine must remain Paused after rejection — state is preserved")
                .isTrue();
        }
    }

    // #1799: a demoted voter (observerMode) that loses and regains quorum must resume to Observing,
    // not Idle -- otherwise it reports itself active and the bridge publishes ACTIVE for a non-voter.
    // The resume decision is `observerMode || !isVoter(self)`; a demotion makes BOTH operands true, so
    // the two tests after this one each make exactly one operand true (kills the single-operand and
    // `&&` variants).
    @Test
    void demotedObserverStaysObservingAfterResume() {
        var routed = new CopyOnWriteArrayList<ClusterStateNotification>();

        startActiveVoter(routed);

        var removal = ReconfigurationCommand.reconfigurationCommand(0, new ClusterConfig(List.of(NODE_2, NODE_3, nodeId("node-4").unwrap())));

        engine.processDecision(new Decision<>(NODE_2, 0, Phase.phase(0), StateValue.V1, Batch.emptyBatch(), Option.some(removal)));
        settle();
        assertThat(engine.isObserving()).as("control: removal demotes to Observing").isTrue();

        assertResumesAsObserver(routed);
    }

    // Only `observerMode` is true: the node is still in the installed roster.
    @Test
    void observerModeInRoster_staysObservingAfterResume() {
        var routed = new CopyOnWriteArrayList<ClusterStateNotification>();

        startActiveVoter(routed);
        engine.authorizeObservation();

        assertResumesAsObserver(routed);
    }

    // Only `!isVoter(self)` is true: the roster was installed without this node and observerMode was never set.
    // Such a node cannot activate, so it is paused while still Syncing; it must not resume as a voter (Idle).
    // Since #3211 it does not resume to Observing either: a pause taken before activation resumes into a fresh sync
    // round, so the node can serve only through activate (and its participation record, #2287).
    @Test
    void nonVoterWithoutObserverMode_resumesIntoSynchronisation() {
        var routed = new CopyOnWriteArrayList<ClusterStateNotification>();

        newEngine(routed, List.of(NODE_2, NODE_3, nodeId("node-4").unwrap()));
        engine.clusterState(ClusterStateNotification.active());
        settle();
        assertThat(engine.isActive()).as("control: a node outside the roster never activates as a voter").isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        settle();
        assertThat(engine.isPaused()).as("control: quorum loss pauses the engine").isTrue();

        var publishedBeforeResume = routed.size();

        network.clearMessages();
        engine.clusterState(ClusterStateNotification.active());
        settle();

        assertThat(engine.isPaused()).as("quorum return must leave Paused").isFalse();
        assertThat(engine.isObserving()).as("#3211: a node paused before activation must not resume to Observing").isFalse();
        assertThat(engine.isActive()).as("a non-voter must not report itself active").isFalse();
        assertThat(network.getMessages()).as("#3211: the resume must start a fresh sync round")
            .anyMatch(RabiaProtocolMessage.Asynchronous.SyncRequest.class::isInstance);
        assertThat(routed.subList(publishedBeforeResume, routed.size())).as("no ACTIVE may be published by the resume")
            .noneMatch(RabiaEnginePauseResumeTest::isActive);
    }

    private void startActiveVoter(List<ClusterStateNotification> routed) {
        newEngine(routed, List.of(NODE_1, NODE_2, NODE_3));
        engine.clusterState(ClusterStateNotification.active());
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        settle();
        assertThat(engine.isActive()).as("control: voter is active").isTrue();
    }

    private void newEngine(List<ClusterStateNotification> routed, List<NodeId> roster) {
        var router = MessageRouter.mutable();

        router.addRoute(ClusterStateNotification.class, routed::add);
        engine.stop().await();
        engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 5), network, stateMachine,
                                   ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()),
                                   ConsensusMetrics.noop(), false, RabiaPersistence.inMemory(),
                                   RabiaEngine.DEFAULT_PHASE_STALL_CHECK, ConsensusBridge.consensusBridge(router));
        engine.initializeVoters(new VoterConfiguration(0, new ClusterConfig(roster)));
    }

    private void assertResumesAsObserver(List<ClusterStateNotification> routed) {
        engine.clusterState(ClusterStateNotification.passive());
        settle();
        assertThat(engine.isPaused()).as("control: quorum loss pauses the engine").isTrue();

        var publishedBeforeResume = routed.size();

        engine.clusterState(ClusterStateNotification.active());
        settle();

        assertThat(engine.isObserving()).as("resume must restore Observing for a non-voter").isTrue();
        assertThat(engine.isActive()).as("a non-voter must not report itself active").isFalse();
        assertThat(routed.subList(publishedBeforeResume, routed.size())).as("no ACTIVE may be published by the resume")
            .noneMatch(RabiaEnginePauseResumeTest::isActive);
    }

    private static boolean isActive(ClusterStateNotification notification) {
        return notification.state() == ClusterStateNotification.State.ACTIVE;
    }

    /// Every engine entry point only queues its work on the engine's executor, so a fixed sleep passes or fails with the load of the
    /// machine (#1605). This returns when everything queued before it has run. The second pass covers work the first batch queued.
    private void settle() {
        engine.settleForTesting().await();
        engine.settleForTesting().await();
    }

    // ==================== Stub Implementations ====================
    // (Duplicated from RabiaEngineTest deliberately — keeps R1 tests independent of the
    //  pre-existing test file's stub evolution. These stubs will be retired alongside
    //  the parent test once a shared test fixture is introduced in a later phase.)

    static class TestTopologyManager implements TopologyManager {
        private final NodeInfo self;
        private final int clusterSize;

        TestTopologyManager(NodeId selfId, int clusterSize) {
            this.self = NodeInfo.nodeInfo(selfId, NodeAddress.nodeAddress("localhost", 5000).unwrap());
            this.clusterSize = clusterSize;
        }

        @Override public NodeInfo self() { return self; }

        @Override public Option<NodeInfo> get(NodeId id) {
            return Option.option(NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("localhost", 5000).unwrap()));
        }

        @Override public int clusterSize() { return clusterSize; }

        @Override public Option<NodeId> reverseLookup(SocketAddress socketAddress) { return Option.empty(); }

        @Override public Promise<Unit> start() { return Promise.success(Unit.unit()); }

        @Override public Promise<Unit> stop() { return Promise.success(Unit.unit()); }

        @Override public TimeSpan pingInterval() { return timeSpan(1).seconds(); }

        @Override public TimeSpan helloTimeout() { return timeSpan(5).seconds(); }

        @Override public Option<NodeState> getState(NodeId id) { return Option.empty(); }

        @Override public List<NodeId> topology() { return java.util.stream.IntStream.rangeClosed(1, clusterSize).mapToObj(index -> nodeId("node-" + index).unwrap()).toList(); }
    }

    static class TestClusterNetwork implements ClusterNetwork {
        private final List<ProtocolMessage> messages = new CopyOnWriteArrayList<>();

        @Override public <M extends ProtocolMessage> Unit broadcast(M message) {
            messages.add(message);
            return Unit.unit();
        }

        @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}

        @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}

        @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}

        @Override public void handleSend(NetworkServiceMessage.Send send) {}

        @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            messages.add(message);
            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override public Promise<Unit> start() { return Promise.success(Unit.unit()); }

        @Override public Promise<Unit> stop() { return Promise.success(Unit.unit()); }

        @Override public int connectedNodeCount() { return 0; }

        @Override public Set<NodeId> connectedPeers() { return Set.of(); }

        @Override public Option<Server> server() { return Option.none(); }

        List<ProtocolMessage> getMessages() { return Collections.unmodifiableList(messages); }

        void clearMessages() { messages.clear(); }
    }

    static class TestStateMachine implements StateMachine<TestCommand> {
        private final List<TestCommand> processedCommands = new CopyOnWriteArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <R> List<R> process(Batch<TestCommand> batch) {
            return batch.commands()
                        .stream()
                        .map(command -> (R) processOne(command))
                        .toList();
        }

        private String processOne(TestCommand command) {
            processedCommands.add(command);
            return "result:" + command.value();
        }

        @Override public org.pragmatica.serialization.Serializer serializer() { return SERIALIZER; }

        @Override public Result<byte[]> makeSnapshot() { return Result.success(new byte[0]); }

        @Override public Result<Unit> restoreSnapshot(byte[] snapshot) { return Result.success(Unit.unit()); }

        @Override public Unit reset() {
            processedCommands.clear();
            return Unit.unit();
        }
    }
}
