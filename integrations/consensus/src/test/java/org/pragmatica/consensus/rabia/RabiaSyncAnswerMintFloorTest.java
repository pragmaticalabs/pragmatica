// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.utility.ULID;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;

/// #4334: the batches pending in a sync answer raise the mint floor of the node that syncs, and never lower it.
class RabiaSyncAnswerMintFloorTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final ULID PENDING = ULID.ulidAbove(ULID.NIL, 5_000_000L);

    private final AtomicLong clock = new AtomicLong(1_000L);
    private final SubmissionIds ids = SubmissionIds.submissionIds(clock::get);
    private RabiaEngine<RabiaEnginePauseResumeTest.TestCommand> engine;

    @BeforeEach
    void setUp() {
        engine = new RabiaEngine<>(new RabiaEnginePauseResumeTest.TestTopologyManager(NODE_1, 3),
                                   new RabiaEnginePauseResumeTest.TestClusterNetwork(),
                                   new RabiaEnginePauseResumeTest.TestStateMachine(),
                                   ProtocolConfig.testConfig(),
                                   ids);
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void processSyncResponse_withAPendingBatch_raisesTheFloorToItsStamp() {
        assertThat(mint()).isLessThan(PENDING);

        var _ = engine.start();
        engine.clusterState(ClusterStateNotification.active());

        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(mintAfter(answerWithPendingBatch(NODE_2))).isGreaterThan(PENDING));
    }

    @Test
    void processSyncResponse_withAPendingBatchBelowAnIdMintedBeforeTheFirstSync_keepsTheFloorAboveThatId() {
        clock.set(10_000_000L);
        var mintedBeforeSync = mint();

        assertThat(mintedBeforeSync).as("the answer's stamp is the lower one").isGreaterThan(PENDING);

        var _ = engine.start();
        engine.clusterState(ClusterStateNotification.active());

        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(activeAfterBothAnswers()).as("the node adopted the answers").isTrue());

        clock.set(1_000L);

        assertThat(mint()).isGreaterThan(mintedBeforeSync);
    }

    private boolean activeAfterBothAnswers() {
        engine.processSyncResponse(answerWithPendingBatch(NODE_2));
        engine.processSyncResponse(answerWithPendingBatch(NODE_3));

        return engine.isActive();
    }

    private static SyncResponse<RabiaEnginePauseResumeTest.TestCommand> answerWithPendingBatch(NodeId sender) {
        var pending = Batch.create(new RabiaEnginePauseResumeTest.TestStateMachine().serializer(),
                                   CorrelationId.stamped(PENDING),
                                   List.of(new RabiaEnginePauseResumeTest.TestCommand("pending")));

        return new SyncResponse<>(sender,
                                  RabiaPersistence.SavedState.savedState(new byte[0], Phase.ZERO, List.of(pending)),
                                  ResponderState.COLD);
    }

    private ULID mintAfter(SyncResponse<RabiaEnginePauseResumeTest.TestCommand> answer) {
        engine.processSyncResponse(answer);

        return mint();
    }

    private ULID mint() {
        return ids.next().stamp().unwrap();
    }
}
