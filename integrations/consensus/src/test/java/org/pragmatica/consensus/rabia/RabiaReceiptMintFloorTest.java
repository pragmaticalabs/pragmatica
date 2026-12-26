// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEnginePauseResumeTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.consensus.NodeId.nodeId;

/// #4334 invariant: after receipt of a stamp a node mints only above it. The clock here never reaches the received stamp, so only the
/// receipt can lift the floor. In the receipt cases the engine is not started, so no other message carries the stamp.
class RabiaReceiptMintFloorTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final ULID RECEIVED = ULID.ulidAbove(ULID.NIL, 5_000_000L);
    private static final long NEWER_EPOCH = 7L;

    private final SubmissionIds ids = SubmissionIds.submissionIds(() -> 1_000L);
    private final MintingStateMachine store = new MintingStateMachine();
    private RabiaEngine<TestCommand> engine;

    @BeforeEach
    void setUp() {
        engine = new RabiaEngine<>(new RabiaEnginePauseResumeTest.TestTopologyManager(NODE_1, 3),
                                   new RabiaEnginePauseResumeTest.TestClusterNetwork(),
                                   store,
                                   ProtocolConfig.testConfig(),
                                   ids);
        assertThat(mint()).as("the clock alone stays below the received stamp").isLessThan(RECEIVED);
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    @Test
    void handleNewBatch_raisesTheFloorToItsStamp() {
        engine.handleNewBatch(new NewBatch<>(NODE_2, received()));

        awaitFloorAboveReceived();
    }

    /// The proposal is of a newer epoch, so it is put aside: its stamp counts all the same.
    @Test
    void processPropose_raisesTheFloorToItsStamp_evenWhenPutAside() {
        engine.processPropose(new Propose<>(NODE_2, NEWER_EPOCH, Phase.ZERO, received()));

        awaitFloorAboveReceived();
    }

    /// The node has not synced, so the decision is buffered: its stamp counts all the same.
    @Test
    void processDecision_raisesTheFloorToItsStamp_evenWhenBuffered() {
        engine.processDecision(new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, received()));

        awaitFloorAboveReceived();
        assertThat(store.appliedBatches.get()).as("the decision was buffered, not applied").isZero();
    }

    @Test
    void processDecision_raisesTheFloorBeforeTheStoreChanges() {
        var _ = engine.start();
        engine.clusterState(ClusterStateNotification.active());
        await().atMost(Duration.ofSeconds(10)).until(this::activeAfterEmptyAnswers);

        engine.processDecision(new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, received()));

        await().atMost(Duration.ofSeconds(10)).until(() -> store.appliedBatches.get() == 1);
        assertThat(store.mintedOverOldContent).singleElement()
                                              .satisfies(minted -> assertThat(minted).isGreaterThan(RECEIVED));
    }

    @Test
    void stop_clearsTheStore_andKeepsTheFloor() {
        engine.handleNewBatch(new NewBatch<>(NODE_2, received()));
        awaitFloorAboveReceived();
        var beforeReset = mint();

        engine.stop().await();

        assertThat(store.resets.get()).as("the stop reset the store").isPositive();
        assertThat(mint()).isGreaterThan(beforeReset);
    }

    private void awaitFloorAboveReceived() {
        await().atMost(Duration.ofSeconds(5))
               .untilAsserted(() -> assertThat(mint()).isGreaterThan(RECEIVED));
    }

    private boolean activeAfterEmptyAnswers() {
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));

        return engine.isActive();
    }

    private Batch<TestCommand> received() {
        return Batch.create(store.serializer(), CorrelationId.stamped(RECEIVED), List.of(new TestCommand("received")));
    }

    private ULID mint() {
        return ids.next().stamp().unwrap();
    }

    /// Mints when a batch reaches it, while it still holds the content from before that batch.
    private final class MintingStateMachine extends RabiaEnginePauseResumeTest.TestStateMachine {
        private final List<ULID> mintedOverOldContent = new CopyOnWriteArrayList<>();
        private final AtomicInteger appliedBatches = new AtomicInteger();
        private final AtomicInteger resets = new AtomicInteger();

        @Override
        public Unit reset() {
            resets.incrementAndGet();

            return super.reset();
        }

        @Override
        public <R> List<R> process(Batch<TestCommand> batch) {
            mintedOverOldContent.add(mint());
            List<R> results = super.process(batch);
            appliedBatches.incrementAndGet();

            return results;
        }
    }
}
