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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;

/// #4334: the batches pending in a sync answer raise the mint floor of the node that syncs.
class RabiaSyncAnswerMintFloorTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final ULID PENDING = ULID.ulidAbove(ULID.NIL, 5_000_000L);

    private final SubmissionIds ids = SubmissionIds.submissionIds(() -> 1_000L);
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
        var serializer = new RabiaEnginePauseResumeTest.TestStateMachine().serializer();
        var pending = Batch.create(serializer,
                                   CorrelationId.stamped(PENDING),
                                   List.of(new RabiaEnginePauseResumeTest.TestCommand("pending")));
        var state = RabiaPersistence.SavedState.savedState(new byte[0], Phase.ZERO, List.of(pending));

        assertThat(mint()).isLessThan(PENDING);

        var _ = engine.start();
        engine.clusterState(ClusterStateNotification.active());

        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(mintAfter(new SyncResponse<>(NODE_2, state, ResponderState.COLD))).isGreaterThan(PENDING));
    }

    private ULID mintAfter(SyncResponse<RabiaEnginePauseResumeTest.TestCommand> answer) {
        engine.processSyncResponse(answer);

        return mint();
    }

    private ULID mint() {
        return ids.next().stamp().unwrap();
    }
}
