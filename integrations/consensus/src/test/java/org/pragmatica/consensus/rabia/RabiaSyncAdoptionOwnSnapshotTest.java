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

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #1020 — which state a node activates on when it synchronises.
///
/// A node keeps no consensus state across a restart, so "own state" is the live state of an engine that was active and had to
/// synchronise again. Activating on it (every response behind self, or a single-node cluster with no peer to adopt from) installs
/// nothing and keeps the live phase. The controls keep the adoption rule where it was: a responder AHEAD of self is the source,
/// and a node with no history adopts the response whatever its phase.
class RabiaSyncAdoptionOwnSnapshotTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final NodeId NODE_4 = nodeId("node-4").unwrap();
    private static final long ACTIVATION_TIMEOUT_MILLIS = 5_000;
    private static final byte[] OWN_SNAPSHOT = "own".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PEER_SNAPSHOT = "peer".getBytes(StandardCharsets.UTF_8);
    private static final Phase OWN_PHASE = Phase.phase(5);

    private final List<RabiaEngine<TestCommand>> engines = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopEngines() {
        engines.forEach(engine -> engine.stop()
                                        .await());
    }

    /// n=3, self at live phase 5, the one responder needed by the cold rule is BEHIND at phase 4.
    /// The adoption floor refuses the response and the node activates on its own live state.
    @Test
    void everyResponderBehind_activatesOnItsOwnLiveState_installsNothing() {
        var stateMachine = new RecordingStateMachine();
        var engine = coldStarted(3, stateMachine);

        LiveHistory.resyncWithHistory(engine, 3, OWN_PHASE, OWN_SNAPSHOT);
        stateMachine.forgetRestored();
        engine.processSyncResponse(cold(NODE_2, Phase.phase(4), PEER_SNAPSHOT));
        assertThat(awaitActive(engine)).as("the cold rule is met and self is the floor").isTrue();
        assertThat(stateMachine.lastRestored()).as("the live state machine already holds this node's own state, so nothing is installed over it")
                  .isNull();
        assertThat(engine.currentPhaseForTesting()).as("the live phase is kept")
                  .isEqualTo(OWN_PHASE);
    }

    /// n=1: no peer can ever answer, so activation rides the sync retry tick with zero responses.
    /// It starts at phase zero with nothing to install.
    @Test
    void singleNode_activatesOnItsOwnState_installsNothing() {
        var stateMachine = new RecordingStateMachine();
        var engine = coldStarted(1, stateMachine, timeSpan(50).millis());

        assertThat(awaitActive(engine)).as("a single-node cluster activates on its own state").isTrue();
        assertThat(stateMachine.lastRestored()).isNull();
        assertThat(engine.currentPhaseForTesting()).isEqualTo(Phase.ZERO);
    }

    /// CONTROL — the adoption rule is untouched: a responder AHEAD of self is the source, and the
    /// state the node activates on is the responder's.
    ///
    /// The property that matters is which state the node ACTIVATES on, so that is what is asserted: the
    /// last install is the responder's, nothing is installed after it, and the phase is the responder's.
    /// (The first install is the set-up's: the history self held before it had to synchronise again.)
    @Test
    void responderAhead_adoptsTheResponder_finalStateIsTheResponders() {
        var stateMachine = new RecordingStateMachine();
        var engine = coldStarted(3, stateMachine);

        LiveHistory.resyncWithHistory(engine, 3, OWN_PHASE, OWN_SNAPSHOT);
        engine.processSyncResponse(cold(NODE_2, Phase.phase(10), PEER_SNAPSHOT));
        assertThat(awaitActive(engine)).isTrue();
        assertThat(stateMachine.restores()).as("the responder's snapshot is the LAST install — the node activates on it, not on its own")
                  .isNotEmpty()
                  .last()
                  .isEqualTo(PEER_SNAPSHOT);
        assertThat(engine.currentPhaseForTesting()).as("the adopted phase is the responder's").isEqualTo(Phase.phase(10));
    }

    /// CONTROL — an amnesiac self (nothing survives a restart) behaves exactly as before:
    /// the cold rule adopts the response, whatever its phase.
    @Test
    void amnesiacSelf_adoptsTheResponder() {
        var stateMachine = new RecordingStateMachine();
        var engine = coldStarted(3, stateMachine);

        engine.processSyncResponse(cold(NODE_2, Phase.phase(4), PEER_SNAPSHOT));
        assertThat(awaitActive(engine)).isTrue();
        assertThat(stateMachine.lastRestored()).isEqualTo(PEER_SNAPSHOT);
    }

    private static SyncResponse<TestCommand> cold(NodeId sender, Phase phase, byte[] snapshot) {
        return new SyncResponse<>(sender,
                                  SyncedState.syncedState(snapshot, phase, List.of()),
                                  ResponderState.COLD);
    }

    private RabiaEngine<TestCommand> coldStarted(int clusterSize,
                                                 StateMachine<TestCommand> stateMachine) {
        return coldStarted(clusterSize, stateMachine, timeSpan(60).seconds());
    }

    private RabiaEngine<TestCommand> coldStarted(int clusterSize,
                                                 StateMachine<TestCommand> stateMachine,
                                                 TimeSpan syncRetryInterval) {
        var network = new TestClusterNetwork();
        var engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, clusterSize),
                                       network,
                                       stateMachine,
                                       ProtocolConfig.consensusConfig(timeSpan(60).seconds(), syncRetryInterval),
                                       ConsensusMetrics.noop(),
                                       false,
                                       timeSpan(50).millis());

        engines.add(engine);
        engine.clusterState(ClusterStateNotification.active());
        if (clusterSize > 1) {
            assertThat(awaitCondition(() -> network.getMessages()
                                                   .stream()
                                                   .anyMatch(SyncRequest.class::isInstance))).as("engine must have started its sync round before responses are delivered")
                      .isTrue();
        }

        return engine;
    }

    private static final class RecordingStateMachine extends TestStateMachine {
        private final List<byte[]> restores = new CopyOnWriteArrayList<>();
        private volatile byte[] lastRestored;

        @Override
        public Result<Unit> restoreSnapshot(byte[] snapshot) {
            restores.add(snapshot);
            lastRestored = snapshot;

            return super.restoreSnapshot(snapshot);
        }

        byte[] lastRestored() {
            return lastRestored;
        }

        void forgetRestored() {
            lastRestored = null;
        }

        /// Every install in order; the last one is the state the machine holds.
        List<byte[]> restores() {
            return List.copyOf(restores);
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
