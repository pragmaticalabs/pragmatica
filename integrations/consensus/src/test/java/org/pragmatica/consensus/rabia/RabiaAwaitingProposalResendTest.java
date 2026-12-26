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
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.PoisonStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.SliceCodec;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4847: a voter that knows its slot decides V1 but holds no majority of equal proposals waits. While it waits, only the
/// stall timer resends the proposals it holds. A resend per received message let two waiting voters feed each other: each
/// resent proposal made its receiver resend all of its own.
///
/// The waiting voter is node-1 of five. It proposed its own batch, holds one other batch from node-2 and node-3, and has
/// never heard the third proposal of that batch, while f+1 round-2 votes already say V1.
class RabiaAwaitingProposalResendTest {
    private static final SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final NodeId NODE_4 = nodeId("node-4").unwrap();
    private static final NodeId NODE_5 = nodeId("node-5").unwrap();
    /// One instance: node-2 and node-3 proposed the same batch, not two batches with equal commands.
    private static final Batch<TestCommand> SHARED = Batch.create(SERIALIZER, List.of(new TestCommand("shared")));
    private static final Phase SLOT = Phase.ZERO;
    private static final int MAJORITY = 3;
    private static final TimeSpan SETTLE = timeSpan(5).seconds();
    private static final TimeSpan TIMER_NEVER_FIRES = timeSpan(1).hours();
    private static final TimeSpan TIMER_FIRES_SOON = timeSpan(50).millis();
    private static final long RESEND_DEADLINE_MILLIS = 5_000;

    private final TestClusterNetwork network = new TestClusterNetwork();
    private RabiaEngine<TestCommand> engine;

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void messageForAwaitingSlot_whileStallTimerIsSilent_sendsNoHeldProposal() {
        startEngine(TIMER_NEVER_FIRES);
        holdProposalsWithoutMajority();
        network.clearMessages();

        startAwaitingProposal();
        assertThat(proposersSent()).as("the vote that starts the wait must not resend held proposals").isEmpty();

        engine.processVoteRound1(new VoteRound1(NODE_4, SLOT, StateValue.V1));
        engine.processVoteRound2(new VoteRound2(NODE_5, SLOT, StateValue.V1));
        engine.processPropose(new Propose<>(NODE_2, SLOT, SHARED));
        settle();

        assertThat(proposersSent()).as("a message during the wait must not resend held proposals").isEmpty();
        assertAwaitingProposal();
    }

    @Test
    void stallTimer_whileSlotAwaitsProposal_resendsEveryHeldProposal() {
        startEngine(TIMER_FIRES_SOON);
        holdProposalsWithoutMajority();
        startAwaitingProposal();
        network.clearMessages();

        awaitResendOf(Set.of(NODE_1, NODE_2, NODE_3));

        assertAwaitingProposal();
    }

    private void startEngine(TimeSpan phaseStallCheck) {
        engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 5),
                                   network,
                                   new PoisonStateMachine(),
                                   ProtocolConfig.testConfig(),
                                   ConsensusMetrics.noop(),
                                   false,
                                   RabiaPersistence.inMemory(),
                                   phaseStallCheck);
        engine.clusterState(ClusterStateNotification.active());
        settle();
        List.of(NODE_2, NODE_3, NODE_4)
            .forEach(peer -> engine.processSyncResponse(new SyncResponse<>(peer,
                                                                           RabiaPersistence.SavedState.empty(),
                                                                           ResponderState.COLD)));
        settle();
        assertThat(engine.isActive()).as("CONTROL: the engine is active").isTrue();
    }

    /// The own batch goes first: an engine with nothing pending would propose the batch it learns from node-2.
    private void holdProposalsWithoutMajority() {
        engine.handleSubmit(new RabiaEngineIO.SubmitCommands<>(List.of(new TestCommand("own"))));
        settle();
        engine.processPropose(new Propose<>(NODE_2, SLOT, SHARED));
        engine.processPropose(new Propose<>(NODE_3, SLOT, SHARED));
        settle();
        assertThat(slot().proposals()).as("CONTROL: three proposals held").containsOnlyKeys(NODE_1, NODE_2, NODE_3);
    }

    /// The round-2 votes go first, so the own round-2 vote, cast on the last round-1 vote, completes f+1 votes for V1.
    private void startAwaitingProposal() {
        List.of(NODE_2, NODE_3, NODE_4)
            .forEach(peer -> engine.processVoteRound2(new VoteRound2(peer, SLOT, StateValue.V1)));
        List.of(NODE_2, NODE_3)
            .forEach(peer -> engine.processVoteRound1(new VoteRound1(peer, SLOT, StateValue.V1)));
        settle();
        assertAwaitingProposal();
    }

    private void assertAwaitingProposal() {
        assertThat(engine.currentPhaseForTesting()).as("CONTROL: the slot is still current").isEqualTo(SLOT);
        assertThat(slot().hasVotedRound2(NODE_1)).as("CONTROL: the voter cast its round-2 vote").isTrue();
        assertThat(slot().processRound2Completion(NODE_1, MAJORITY, MAJORITY))
            .as("CONTROL: the slot waits for a proposal")
            .isInstanceOf(Round2Outcome.AwaitingProposal.class);
    }

    private void awaitResendOf(Set<NodeId> proposers) {
        var deadline = System.currentTimeMillis() + RESEND_DEADLINE_MILLIS;

        while (!proposersSent().containsAll(proposers) && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(proposersSent()).as("the stall timer must resend every held proposal under its proposer's id")
                                   .isEqualTo(proposers);
    }

    private Set<NodeId> proposersSent() {
        return network.getMessages()
                      .stream()
                      .filter(Propose.class::isInstance)
                      .map(message -> ((Propose<?>) message).sender())
                      .collect(Collectors.toSet());
    }

    private PhaseData<TestCommand> slot() {
        return engine.phaseDataForTesting(SLOT).unwrap();
    }

    private void settle() {
        engine.settleForTesting().await(SETTLE).unwrap();
    }
}
