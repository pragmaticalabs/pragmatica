// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.rabia.RabiaEnginePauseResumeTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.utility.ULID;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;

/// #4334: a voter that refused a submission tells a proposer that skipped the slot that it was refused, and why.
class RabiaRefusedOutcomeAnswerTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final Refusal REFUSAL = new Refusal(1L, Option.some(ULID.ulidAbove(ULID.NIL, 5_000_000L)));

    private final RefusingStateMachine store = new RefusingStateMachine();
    private final RabiaEnginePauseResumeTest.TestClusterNetwork network = new RabiaEnginePauseResumeTest.TestClusterNetwork();
    private RabiaEngine<TestCommand> engine;

    @BeforeEach
    void setUp() {
        engine = new RabiaEngine<>(new RabiaEnginePauseResumeTest.TestTopologyManager(NODE_1, 3),
                                   network,
                                   store,
                                   ProtocolConfig.testConfig());
        var _ = engine.start();
        engine.clusterState(ClusterStateNotification.active());
        await().atMost(Duration.ofSeconds(10)).until(this::activeAfterEmptyAnswers);
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void processPropose_ofARefusedSubmission_isAnsweredWithTheRefusal() {
        var batch = Batch.create(store.serializer(), List.of(new TestCommand("refused")));

        engine.processDecision(new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, batch));
        await().atMost(Duration.ofSeconds(10)).until(() -> !engine.currentPhaseForTesting().equals(Phase.ZERO));

        engine.processPropose(new Propose<>(NODE_3, engine.currentPhaseForTesting(), batch));

        await().atMost(Duration.ofSeconds(10)).until(() -> !answers().isEmpty());
        assertThat(answers()).first()
                             .isEqualTo(new BatchCommitted(NODE_1, batch.id(), batch.correlationIds(), SubmissionOutcome.refused(REFUSAL)));
    }

    private List<BatchCommitted> answers() {
        return network.getMessages()
                      .stream()
                      .filter(BatchCommitted.class::isInstance)
                      .map(BatchCommitted.class::cast)
                      .toList();
    }

    private boolean activeAfterEmptyAnswers() {
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));

        return engine.isActive();
    }

    private record Refusal(long revision, Option<ULID> stampToPass) implements SubmissionRefusal {
        @Override
        public String message() {
            return "refused";
        }
    }

    private static final class RefusingStateMachine extends RabiaEnginePauseResumeTest.TestStateMachine {
        @Override
        public <R> Result<List<R>> applyCommitted(Batch<TestCommand> batch, long nextSlot) {
            return REFUSAL.result();
        }
    }
}
