package org.pragmatica.consensus.rabia;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaPersistence.SavedState;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4775 — a voter-change listener that throws takes the path of a throw in the store's apply: the engine tells the state
/// machine to stop its owner ([org.pragmatica.consensus.StateMachine#stopOwner]). The product store turns that into the node
/// halt with exit code 70 (`AetherNodeStoreThrowHaltTest` in `aether/node`).
class RabiaVoterListenerThrowTest {
    private static final NodeId A = new NodeId("node-1");
    private static final NodeId B = new NodeId("node-2");
    private static final NodeId C = new NodeId("node-3");
    private static final NodeId D = new NodeId("node-4");
    private static final ClusterConfig GENESIS_ROSTER = new ClusterConfig(List.of(A, B, C));
    private static final ClusterConfig GROWN = new ClusterConfig(List.of(A, B, C, D));
    private final StopRecordingMachine machine = new StopRecordingMachine();
    private RabiaEngine<TestCommand> engine;

    @AfterEach void stop() { engine.stop().await(); }

    @Test void listenerThrow_onADecidedVoterChange_stopsTheOwnerOnce() {
        var thrown = new IllegalStateException("listener");

        engine = activeVoter();
        engine.onVoterConfiguration(configuration -> { if (configuration.epoch() == 1) { throw thrown; } });
        decideGrowth();

        assertThat(machine.stops).as("a listener throw must stop the node, not be logged and passed over").containsExactly(thrown);
    }

    @Test void listenerError_onADecidedVoterChange_stopsTheOwnerOnce() {
        var thrown = new AssertionError("listener");

        engine = activeVoter();
        engine.onVoterConfiguration(configuration -> { if (configuration.epoch() == 1) { throw thrown; } });
        decideGrowth();

        assertThat(machine.stops).as("an Error is not exempt").containsExactly(thrown);
    }

    @Test void quietListener_onADecidedVoterChange_stopsNothing() {
        var seen = new CopyOnWriteArrayList<VoterConfiguration>();

        engine = activeVoter();
        engine.onVoterConfiguration(seen::add);
        decideGrowth();

        assertThat(seen).as("control: called with the installed roster at registration, then with the change")
                        .containsExactly(new VoterConfiguration(0, GENESIS_ROSTER), new VoterConfiguration(1, GROWN));
        assertThat(machine.stops).isEmpty();
    }

    private void decideGrowth() {
        engine.processDecision(new Decision<>(B, 0, Phase.phase(0), StateValue.V1, Batch.emptyBatch(),
                                              Option.some(ReconfigurationCommand.reconfigurationCommand(0, GROWN))));
        engine.settleForTesting().await();
        engine.settleForTesting().await();
    }

    private RabiaEngine<TestCommand> activeVoter() {
        var created = new RabiaEngine<>(new TestTopologyManager(A, 5), new TestClusterNetwork(), machine,
            ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()),
            ConsensusMetrics.noop(), false, RabiaPersistence.inMemory());

        assertThat(created.initializeVoters(new VoterConfiguration(0, GENESIS_ROSTER)).isSuccess()).isTrue();
        created.clusterState(ClusterStateNotification.active());
        created.processSyncResponse(new SyncResponse<>(B, SavedState.empty(), ResponderState.COLD));
        created.processSyncResponse(new SyncResponse<>(C, SavedState.empty(), ResponderState.COLD));
        created.settleForTesting().await();
        created.settleForTesting().await();
        assertThat(created.isActive()).isTrue();

        return created;
    }

    private static final class StopRecordingMachine extends TestStateMachine {
        private final List<Throwable> stops = new CopyOnWriteArrayList<>();

        @Override
        public Unit stopOwner(String step, Throwable cause) {
            stops.add(cause);

            return Unit.unit();
        }
    }
}
