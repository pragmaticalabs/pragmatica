/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #1020, #4810: the snapshot the engine keeps for its COLD sync answer after an adoption. A failure to take it is logged at ERROR
/// and does not fence the node: Rabia is in memory, the node runs on the state it has just restored, and only a COLD answer it may
/// give later is older (or absent). The fence and its exit code 75 (#1468, #1516) went with the persistence interface.
///
/// **The log assertions are deliberately positive.** A renamed logger or a detached appender leaves the capture EMPTY, which fails
/// the failing arm. The control runs the identical adoption with a SUCCEEDING snapshot and logs no failure.
class RabiaRestoredStateSaveFailureLogTest {
    private static final String LOGGER_NAME = RabiaEngine.class.getName();
    private static final String SAVE_FAILURE_FRAGMENT = "adopted a state but failed to save it";
    private static final Phase PEER_PHASE = Phase.phase(10);
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final long ACTIVATION_TIMEOUT_MILLIS = 5_000;
    private static final byte[] PEER_SNAPSHOT = "peer".getBytes(StandardCharsets.UTF_8);
    private static final Cause DISK_FULL = Causes.cause("no space left on device");

    private final List<RabiaEngine<TestCommand>> engines = new CopyOnWriteArrayList<>();

    private LogCapture appender;

    @BeforeEach
    void setUp() {
        appender = LogCapture.capture(LOGGER_NAME, Level.ERROR, false);
    }

    @AfterEach
    void tearDown() {
        engines.forEach(engine -> engine.stop()
                                        .await());

        appender.close();
    }

    @Test
    void syncAdoptionSaveFails_activatesOnTheAdoptedState_andLogsAtError() {
        var stateMachine = new RecordingStateMachine(DISK_FULL.result());
        var engine = coldStarted(3, stateMachine);

        engine.processSyncResponse(cold(NODE_2, PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitActive(engine)).as("a failed save does not fence the node").isTrue();
        assertThat(stateMachine.lastRestored()).isEqualTo(PEER_SNAPSHOT);
        assertThat(awaitCondition(() -> saveFailures().anyMatch(message -> message.contains(DISK_FULL.message()))))
            .as("a failed save after adoption must be logged at ERROR with its cause")
            .isTrue();
    }

    /// CONTROL: the identical adoption with a SUCCEEDING save logs no failure, so the test above observes the save.
    @Test
    void syncAdoptionSaveSucceeds_activatesWithoutFailureLog() {
        var stateMachine = new RecordingStateMachine(Result.success(PEER_SNAPSHOT));
        var engine = coldStarted(3, stateMachine);

        engine.processSyncResponse(cold(NODE_2, PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitActive(engine)).isTrue();
        assertThat(stateMachine.lastRestored()).isEqualTo(PEER_SNAPSHOT);
        assertThat(saveFailures()).isEmpty();
    }

    /// An invalid initial electorate fails the constructor's `initializeVoters`, and the engine records it as the authority failure.
    @Test
    void constructorFailure_setsTheAuthorityFailure() {
        var engine = startedOn(new TestTopologyManager(NODE_1, 0), new RecordingStateMachine(Result.success(PEER_SNAPSHOT)), false).engine();

        assertThat(engine.voterReconfigurationStatus().failure()).contains("at least one member");
    }

    /// While genesis is pending the engine neither adopts nor restores, however many cold sync answers arrive.
    @Test
    void genesisPending_repeatedSyncAnswers_adoptNothing() {
        var stateMachine = new RecordingStateMachine(DISK_FULL.result());
        var engine = startedOn(new TestTopologyManager(NODE_1, 3), stateMachine, true).engine();

        for (var round = 0; round < 50; round++) {
            engine.processSyncResponse(cold(NODE_2, PEER_PHASE, PEER_SNAPSHOT));
            assertThat(engine.isGenesisPending()).as("precondition: genesis is still pending at round " + round).isTrue();
        }
        assertThat(stateMachine.lastRestored()).as("nothing was adopted while genesis was pending").isNull();
        assertThat(saveFailures()).isEmpty();
    }

    private Stream<String> saveFailures() {
        return appender.messages(Level.ERROR)
                       .stream()
                       .filter(message -> message.contains(SAVE_FAILURE_FRAGMENT));
    }

    private static SyncResponse<TestCommand> cold(NodeId sender, Phase phase, byte[] snapshot) {
        return new SyncResponse<>(sender,
                                  SyncedState.syncedState(snapshot, phase, List.of()),
                                  ResponderState.COLD);
    }

    private RabiaEngine<TestCommand> coldStarted(int clusterSize,
                                                 StateMachine<TestCommand> stateMachine) {
        var started = started(clusterSize, stateMachine);

        assertThat(awaitCondition(() -> started.network()
                                               .getMessages()
                                               .stream()
                                               .anyMatch(SyncRequest.class::isInstance))).as("engine must have started its sync round before responses are delivered")
                  .isTrue();

        return started.engine();
    }

    private record Started(RabiaEngine<TestCommand> engine, TestClusterNetwork network) {}

    /// Constructs and notifies the engine without waiting for a sync round.
    private Started started(int clusterSize,
                            StateMachine<TestCommand> stateMachine) {
        return startedOn(new TestTopologyManager(NODE_1, clusterSize), stateMachine, false);
    }

    private Started startedOn(TestTopologyManager topology,
                              StateMachine<TestCommand> stateMachine,
                              boolean pendingGenesis) {
        var network = new TestClusterNetwork();
        var engine = new RabiaEngine<>(topology,
                                       network,
                                       stateMachine,
                                       ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()),
                                       ConsensusMetrics.noop(),
                                       false,
                                       timeSpan(50).millis());

        engines.add(engine);
        if (pendingGenesis) {
            assertThat(engine.deferGenesis().isSuccess()).isTrue();
        }
        engine.clusterState(ClusterStateNotification.active());

        return new Started(engine, network);
    }

    private static final class RecordingStateMachine extends TestStateMachine {
        private final Result<byte[]> snapshot;
        private volatile byte[] lastRestored;

        RecordingStateMachine(Result<byte[]> snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public Result<byte[]> makeSnapshot() {
            return snapshot;
        }

        @Override
        public Result<Unit> restoreSnapshot(byte[] snapshot) {
            lastRestored = snapshot;

            return super.restoreSnapshot(snapshot);
        }

        byte[] lastRestored() {
            return lastRestored;
        }
    }

    private static boolean awaitActive(RabiaEngine<TestCommand> engine) {
        return awaitCondition(engine::isActive);
    }

    private static boolean awaitCondition(BooleanSupplier condition) {
        var deadline = System.nanoTime() + MILLISECONDS.toNanos(ACTIVATION_TIMEOUT_MILLIS);

        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }

            Thread.onSpinWait();
        }

        return condition.getAsBoolean();
    }
}
