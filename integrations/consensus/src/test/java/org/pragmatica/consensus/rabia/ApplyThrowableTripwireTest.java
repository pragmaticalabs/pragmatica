// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.PoisonStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Wave 1 RT tripwire for the apply boundary (spec `rabia.md` T-22: an `ApplyThrowable` moves the engine to STOPPED, does
/// NOT mark the slot decided, does NOT advance `currentPhase`, fails local promises `EngineHalted`, logs FATAL and invokes
/// the fatal node-halt callback). Today a throw from `StateMachine.process` of a decided batch is caught in
/// `safeExecute` (`Consensus apply boundary failed`), the engine stays active, and the slot is already marked decided when
/// the throw happens. This is the apply, not `onPhaseCompleted`, which stays outside fail-stop (Q8 (a)); the thread-identity
/// pin of the same catch is `RabiaEngineApplyContainmentTest`, which says nothing about the engine's state after the throw.
/// The ENABLED test pins that state; the `@Disabled` twin carries the assertion lane RJ4 enables. The parts of T-22 the
/// engine already satisfies by accident (`currentPhase` does not advance, since the throw skips `advancePhase`) are not
/// pinned, because the flip does not change them.
class ApplyThrowableTripwireTest {
    private static final SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    /// The command value `PoisonStateMachine.process` throws on.
    private static final String POISON = "poison";
    private static final TimeSpan SETTLE = timeSpan(5).seconds();

    private final PoisonStateMachine stateMachine = new PoisonStateMachine();
    private RabiaEngine<TestCommand> engine;

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void throwFromApplyOfADecidedBatch_leavesTheEngineActive_pinsCurrentBehaviour() {
        startEngine();

        decidePoisonBatch();

        assertThat(stateMachine.poisonAttempts.get()).as("control: the throwing apply seam was reached exactly once").isEqualTo(1);
        assertThat(engine.isActive())
            .as("TRIPWIRE: today the throw is swallowed by safeExecute and the engine stays active. Lane RJ4 (rabia.md T-22) "
                + "moves it to STOPPED: delete this pin and enable throwFromApplyOfADecidedBatch_stopsTheEngine")
            .isTrue();
        assertThat(slotDecided())
            .as("TRIPWIRE: today the slot is marked decided before the apply throws. Lane RJ4 (rabia.md T-22) must not mark it")
            .isTrue();
    }

    @Disabled("RJ4: rabia.md T-22 (ApplyThrowable -> STOPPED; the slot is not marked decided)")
    @Test
    void throwFromApplyOfADecidedBatch_stopsTheEngine() {
        startEngine();

        decidePoisonBatch();

        assertThat(stateMachine.poisonAttempts.get()).as("control: the throwing apply seam was reached exactly once").isEqualTo(1);
        assertThat(engine.isActive()).as("an ApplyThrowable must stop the engine").isFalse();
        assertThat(slotDecided()).as("an ApplyThrowable must not mark the slot decided").isFalse();
    }

    private void startEngine() {
        engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 3), new TestClusterNetwork(), stateMachine, ProtocolConfig.testConfig());
        engine.clusterState(ClusterStateNotification.active());
        settle();
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        settle();
        assertThat(engine.isActive()).as("control: the engine settled active before the poison batch").isTrue();
    }

    private void decidePoisonBatch() {
        engine.processDecision(new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, Batch.create(SERIALIZER, List.of(new TestCommand(POISON)))));
        settle();
    }

    private boolean slotDecided() {
        return engine.phaseDataForTesting(Phase.ZERO)
                     .map(PhaseData::isDecided)
                     .or(false);
    }

    private void settle() {
        engine.settleForTesting().await(SETTLE).unwrap();
    }
}
