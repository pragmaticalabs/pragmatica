package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineTest.*;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.*;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4502, probe, red on purpose: what a voter removed by a reconfiguration can still get through the engine.
/// The control passes; the other two tests fail until the gap is closed.
class RemovedVoterSubmissionProbeTest {
    private static final NodeId A = new NodeId("node-1");
    private static final NodeId B = new NodeId("node-2");
    private static final NodeId C = new NodeId("node-3");
    private static final NodeId D = new NodeId("node-4");
    private static final ClusterConfig GENESIS_ROSTER = new ClusterConfig(List.of(A, B, C));
    private static final ClusterConfig WITHOUT_SELF = new ClusterConfig(List.of(B, C, D));
    private final TestClusterNetwork network = new TestClusterNetwork();
    private final TestStateMachine machine = new TestStateMachine();
    private final List<ClusterStateNotification> routed = new CopyOnWriteArrayList<>();
    private RabiaEngine<TestCommand> engine;

    @AfterEach void stop() { if (engine != null) { engine.stop().await(); } }

    @Test void control_submittedAfterTheDemotion_isRefused() {
        engine = activeVoter();
        engine.processDecision(removalDecision());
        settle();
        assertThat(engine.isObserving()).isTrue();
        var late = engine.<String>apply(List.of(new TestCommand("read")));
        assertThat(late.await(timeSpan(5).seconds()).isFailure()).as("an observer's submit is refused").isTrue();
    }

    @Test void submittedBeforeTheDemotion_isNotAnsweredAfterIt() {
        engine = activeVoter();
        var read = engine.<String>apply(List.of(new TestCommand("read")));
        settle();
        var batch = submitted();

        engine.processDecision(removalDecision());
        settle();
        assertThat(engine.isObserving()).as("control: demoted before the read's slot").isTrue();
        engine.processDecision(new Decision<>(B, 1, Phase.phase(1), StateValue.V1, batch, Option.none()));
        settle();
        var answer = read.await(timeSpan(5).seconds());

        assertThat(answer.isSuccess()).as("a non-voter's read is answered: " + answer).isFalse();
    }

    @Test void voterWithTheNewRoster_doesNotQueueABatchOfTheRemovedVoter() {
        engine = activeVoter();
        engine.apply(List.of(new TestCommand("read")));
        settle();
        var batch = submitted();
        engine.stop().await();

        engine = activeVoter();
        var command = ReconfigurationCommand.reconfigurationCommand(0, new ClusterConfig(List.of(A, B, D)));
        engine.processDecision(new Decision<>(B, 0, Phase.phase(0), StateValue.V1, Batch.emptyBatch(), Option.some(command)));
        settle();
        assertThat(engine.isObserving()).as("control: this node stays a voter").isFalse();
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(C, batch));
        settle();

        assertThat(engine.pendingBatchCountForTesting()).as("batch of removed voter C queued").isZero();
    }

    @SuppressWarnings("unchecked")
    private Batch<TestCommand> submitted() {
        return network.getMessages().stream()
                      .filter(RabiaProtocolMessage.Asynchronous.NewBatch.class::isInstance)
                      .map(message -> ((RabiaProtocolMessage.Asynchronous.NewBatch<TestCommand>) message).batch())
                      .reduce((_, last) -> last).orElseThrow();
    }

    private static Decision<TestCommand> removalDecision() {
        var command = ReconfigurationCommand.reconfigurationCommand(0, WITHOUT_SELF);

        return new Decision<>(B, 0, Phase.phase(0), StateValue.V1, Batch.emptyBatch(), Option.some(command));
    }

    private RabiaEngine<TestCommand> activeVoter() {
        var router = MessageRouter.mutable();

        router.addRoute(ClusterStateNotification.class, routed::add);
        var created = new RabiaEngine<>(new TestTopologyManager(A, 5), network, machine,
            ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()),
            ConsensusMetrics.noop(), false, RabiaPersistence.inMemory(), RabiaEngine.DEFAULT_PHASE_STALL_CHECK,
            ConsensusBridge.consensusBridge(router));
        assertThat(created.initializeVoters(new VoterConfiguration(0, GENESIS_ROSTER)).isSuccess()).isTrue();
        created.clusterState(ClusterStateNotification.active());
        created.processSyncResponse(new SyncResponse<>(B, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        created.processSyncResponse(new SyncResponse<>(C, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        created.settleForTesting().await();
        created.settleForTesting().await();
        assertThat(created.isActive()).isTrue();
        return created;
    }

    private void settle() { engine.settleForTesting().await(); engine.settleForTesting().await(); }
}
