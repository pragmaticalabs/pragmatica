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
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins what a `Syncing` engine that already holds history answers to a sync request: COLD, with the phase, snapshot,
/// pending batches and voter configuration it saved at its last pause or adoption. An empty answer there would let a joiner
/// that hears only COLD answers adopt phase 0 and an empty store: lost data. The engine re-enters `Syncing` through a
/// far-future Propose, the production trigger. Each test decides one more slot after the save, so the saved state differs
/// from the live one and the answer is known to come from the save.
class RabiaColdAnswerTest {
    private static final int ENGINE = 0;
    private static final int PEER = 1;
    private static final TestCommand FIRST = new TestCommand("first");

    private final ScheduledCluster cluster = new ScheduledCluster(3, 0);

    @AfterEach
    void tearDown() {
        cluster.stop();
    }

    @Test
    void syncingEngine_answersColdWithTheStateSavedAtItsPause() {
        startWithOneDecidedBatch();

        var pending = batch("pending");

        engine().handleNewBatch(new NewBatch<>(cluster.members.get(PEER), pending));
        cluster.settle();

        var savedPhase = engine().currentPhaseForTesting();

        assertThat(savedPhase).as("control: a decided slot moved the phase").isNotEqualTo(Phase.ZERO);
        engine().clusterState(ClusterStateNotification.passive());
        cluster.settle();
        assertThat(engine().isPaused()).as("control: paused").isTrue();
        engine().clusterState(ClusterStateNotification.active());
        cluster.settle();

        var answer = answerAfterResync(savedPhase);

        assertSavedState(answer, savedPhase);
        assertThat(answer.state().pendingBatches()).as("pending batches").isEqualTo(List.of(pending));
    }

    @Test
    void syncingEngine_answersColdWithTheStateItAdopted() {
        startWithOneDecidedBatch();

        var adoptedPhase = cluster.engines.get(PEER).currentPhaseForTesting();

        assertThat(adoptedPhase).as("control: a decided slot moved the phase").isNotEqualTo(Phase.ZERO);
        cluster.blocked = _ -> false;
        cluster.restart(ENGINE);
        engine().clusterState(ClusterStateNotification.active());
        cluster.pumpUntil(() -> engine().isActive());
        isolate();
        assertThat(engine().currentPhaseForTesting()).as("control: adopted the peers' phase").isEqualTo(adoptedPhase);

        var answer = answerAfterResync(adoptedPhase);

        assertSavedState(answer, adoptedPhase);
        assertThat(answer.state().pendingBatches()).as("pending batches").isEmpty();
    }

    private void assertSavedState(SyncResponse<?> answer, Phase savedPhase) {
        assertThat(answer.responder()).as("responder state").isEqualTo(ResponderState.COLD);
        assertThat(answer.state().lastCommittedPhase()).as("saved phase").isEqualTo(savedPhase);
        assertThat(new String(answer.state().snapshot(), StandardCharsets.UTF_8)).as("saved snapshot").isEqualTo(FIRST.value());
        assertThat(answer.state().configuration().unwrap()).as("voter configuration")
                                                           .isEqualTo(new VoterConfiguration(0, new ClusterConfig(cluster.members)));
    }

    /// Decides one more slot, so live and saved state differ, sends the engine back to `Syncing` and asks it for its state.
    private SyncResponse<?> answerAfterResync(Phase savedPhase) {
        engine().processDecision(new Decision<>(cluster.members.get(PEER), savedPhase, StateValue.V1, batch("later")));
        cluster.settle();
        assertThat(engine().currentPhaseForTesting()).as("control: the live state moved past the saved one").isGreaterThan(savedPhase);
        engine().processPropose(new Propose<>(cluster.members.get(PEER), Phase.phase(500), batch("trigger")));
        cluster.settle();
        assertThat(engine().isActive()).as("control: the engine is synchronising again").isFalse();
        cluster.emitted.clear();
        engine().handleSyncRequest(new SyncRequest(cluster.members.get(PEER)));
        cluster.settle();

        var answers = cluster.emitted.stream()
                                     .filter(delivery -> delivery.source() == ENGINE && delivery.target() == PEER)
                                     .map(ScheduledCluster.Delivery::message)
                                     .filter(SyncResponse.class::isInstance)
                                     .toList();

        assertThat(answers).as("one answer to one request").hasSize(1);

        return (SyncResponse<?>) answers.getFirst();
    }

    private void startWithOneDecidedBatch() {
        cluster.start();
        engine().apply(List.of(FIRST));
        cluster.pumpUntil(() -> cluster.machines.stream().allMatch(machine -> machine.getProcessedCommands().contains(FIRST)));
        cluster.pumpUntil(() -> cluster.pending.isEmpty() && cluster.emitted.isEmpty());
        isolate();
    }

    /// From here on the test hands the engine its input itself; nothing the engines send is delivered.
    private void isolate() {
        cluster.blocked = _ -> true;
        cluster.settle();
    }

    private RabiaEngine<TestCommand> engine() {
        return cluster.engines.get(ENGINE);
    }

    private Batch<TestCommand> batch(String value) {
        return Batch.create(cluster.machines.getFirst().serializer(), List.of(new TestCommand(value)));
    }
}
