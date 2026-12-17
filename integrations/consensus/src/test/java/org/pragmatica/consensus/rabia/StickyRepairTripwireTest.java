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
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.RoundRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.rabia.RabiaStalePhaseGuardsTest.RecordingNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Wave 1 RT tripwire for sticky slot-repair suppression (spec `rabia.md` row 21: departed from sticky per-(peer, slot)
/// suppression; `repairRequests` is cleared on every `SlotResendTick` and on every `currentPhase` advance, so a lost
/// `RoundRequest` is never suppressed for more than one tick). Today `RabiaEngine.requestSlotRepair` remembers the phase
/// it asked a peer about and sends nothing more to that peer for that phase, however many ticks pass. It is reached the
/// production way, by a ballot of a newer voter epoch (`deferIfNewerEpoch`). The ENABLED test pins that; the `@Disabled`
/// twin carries the assertion lane RJ2 enables. The tick is the phase-stall tick, the only periodic tick the engine has
/// today; RJ2 swaps in the `SlotResendTick` driver when it introduces it.
class StickyRepairTripwireTest {
    private static final SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final long NEWER_EPOCH = 1;
    private static final TimeSpan SETTLE = timeSpan(5).seconds();
    /// 60 s timers: the quiet-slot probe (a RoundRequest to every voter on each sync-retry tick) never fires, so every
    /// RoundRequest the test counts comes from `requestSlotRepair`.
    private static final ProtocolConfig QUIET_CONFIG = ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds());

    private final RecordingNetwork network = new RecordingNetwork();
    private RabiaEngine<TestCommand> engine;

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void secondRoundRequestToTheSamePeerForTheSamePhase_isSuppressedAcrossTicks_pinsCurrentBehaviour() {
        startEngine();

        deliverNewerEpochBallotFromNode3();
        assertThat(roundRequestsToNode3()).as("control: the first newer-epoch ballot asks its sender to repair the slot").isEqualTo(1);
        tick();
        deliverNewerEpochBallotFromNode3();

        assertThat(roundRequestsToNode3())
            .as("TRIPWIRE: today the repair request to a peer for a phase is sticky and a lost RoundRequest is never re-sent. "
                + "Lane RJ2 (rabia.md row 21) clears it on every SlotResendTick: delete this pin and enable "
                + "secondRoundRequestAfterATick_isSent")
            .isEqualTo(1);
    }

    @Disabled("RJ2: rabia.md row 21 (repairRequests cleared on every SlotResendTick, so a lost RoundRequest is suppressed for at most one tick)")
    @Test
    void secondRoundRequestAfterATick_isSent() {
        startEngine();

        deliverNewerEpochBallotFromNode3();
        tick();
        deliverNewerEpochBallotFromNode3();

        assertThat(roundRequestsToNode3()).as("a tick lifts the suppression: the repair request is sent again").isEqualTo(2);
    }

    private void startEngine() {
        engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 3), network, new PoisonStateMachine(), QUIET_CONFIG);
        engine.clusterState(ClusterStateNotification.active());
        settle();
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        settle();
        network.sends.clear();
    }

    private void deliverNewerEpochBallotFromNode3() {
        engine.processPropose(new Propose<>(NODE_3, NEWER_EPOCH, Phase.ZERO, Batch.create(SERIALIZER, List.of(new TestCommand("ahead")))));
        settle();
    }

    private void tick() {
        engine.runPhaseStallCheckForTesting();
        settle();
    }

    private long roundRequestsToNode3() {
        return network.sends.stream()
                            .filter(sent -> sent.recipient().equals(NODE_3))
                            .filter(sent -> sent.message() instanceof RoundRequest)
                            .count();
    }

    private void settle() {
        engine.settleForTesting().await(SETTLE).unwrap();
    }
}
