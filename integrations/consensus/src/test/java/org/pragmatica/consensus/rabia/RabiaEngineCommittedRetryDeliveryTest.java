// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.PoisonStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4333: a retry of a committed submission is told "applied" only once the state machine has delivered what the commit
/// notified, on both paths that answer it (this voter's ledger, and a peer's `BatchCommitted`), and is always answered: a gate
/// that fails, a stop and a gate that never opens each end the caller's wait without a success.
class RabiaEngineCommittedRetryDeliveryTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final TimeSpan APPLY_TIMEOUT = timeSpan(2).seconds();
    private static final TimeSpan ANSWERED = timeSpan(10).seconds();
    private static final Cause DELIVERY_CLOSED = Causes.cause("delivery closed");
    private static final List<TestCommand> COMMANDS = List.of(new TestCommand("once"));

    private final HoldingStateMachine stateMachine = new HoldingStateMachine();
    private final TestClusterNetwork network = new TestClusterNetwork() {
        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of(NODE_2, NODE_3);
        }
    };
    private final CorrelationId submission = CorrelationId.randomCorrelationId();
    private RabiaEngine<TestCommand> engine;

    private void start(ProtocolConfig config) {
        engine = new RabiaEngine<>(new ElectorateTopology(), network, stateMachine, config);
        engine.clusterState(ClusterStateNotification.active());
        settle();
        engine.processSyncResponse(new SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        settle();
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    /// Invariant: no caller is told "applied" for a write not yet visible here (ledger path).
    @Test
    void retryAnsweredFromTheLedger_waitsForTheDelivery() {
        start(ProtocolConfig.testConfig());
        var batch = commitTheSubmission();
        var retry = submit();

        assertHeld(retry);
        stateMachine.releaseAll();

        assertThat(retry.await(ANSWERED)).isEqualTo(applied(batch));
    }

    /// Invariant: no caller is told "applied" for a write not yet visible here (peer's answer).
    @Test
    void callerAnsweredByAPeersBatchCommitted_waitsForTheDelivery() {
        start(ProtocolConfig.testConfig());
        var waiting = submit();
        var batch = submittedBatch();

        learnCommitted(batch);
        assertHeld(waiting);
        stateMachine.releaseAll();

        assertThat(waiting.await(ANSWERED)).isEqualTo(applied(batch));
    }

    /// Invariant (#4334): the next submission of a caller told of a refusal is above the refusing stamp (peer's answer). This node never
    /// applied the slot, so the peer's answer is the only place it learns the stamp from.
    @Test
    void callerAnsweredByAPeersRefusal_nextSubmissionIsAboveTheRefusingStamp() {
        start(ProtocolConfig.testConfig());
        var refusing = ULID.ulidAbove(ULID.NIL, System.currentTimeMillis() + 3_600_000L);
        var refusal = new RefusedByStamp(refusing);
        var waiting = submit();

        assertThat(engine.submissionIds().next().stamp().unwrap()).as("control: the clock is below the stamp").isLessThan(refusing);
        learnCommitted(submittedBatch(), SubmissionOutcome.refused(refusal));
        stateMachine.releaseAll();

        assertThat(waiting.await(ANSWERED)).isEqualTo(refusal.result());
        assertThat(engine.submissionIds().next().stamp().unwrap()).isGreaterThan(refusing);
    }

    /// Invariant: a delivery that failed is never reported as applied (ledger path).
    @Test
    void retryAnsweredFromTheLedger_getsTheCauseOfAFailedDelivery() {
        start(ProtocolConfig.testConfig());
        commitTheSubmission();
        var retry = submit();

        assertHeld(retry);
        stateMachine.failAll(DELIVERY_CLOSED);

        assertThat(retry.await(ANSWERED)).isEqualTo(DELIVERY_CLOSED.result());
    }

    /// Invariant: a delivery that failed is never reported as applied (peer's answer).
    @Test
    void callerAnsweredByAPeersBatchCommitted_getsTheCauseOfAFailedDelivery() {
        start(ProtocolConfig.testConfig());
        var waiting = submit();

        learnCommitted(submittedBatch());
        assertHeld(waiting);
        stateMachine.failAll(DELIVERY_CLOSED);

        assertThat(waiting.await(ANSWERED)).isEqualTo(DELIVERY_CLOSED.result());
    }

    /// Invariant: no caller is left unresolved. The caller stays registered while its delivery is held, so a stop ends its wait.
    @Test
    void stopWhileTheDeliveryIsHeld_answersTheCallerNodeInactive() {
        start(ProtocolConfig.testConfig());
        var waiting = submit();

        learnCommitted(submittedBatch());
        assertHeld(waiting);
        engine.stop().await(ANSWERED).unwrap();

        assertThat(waiting.await(ANSWERED)).isEqualTo(new ConsensusError.NodeInactive(NODE_1).result());
    }

    /// Invariant: no caller is left unresolved. A delivery that never completes ends in the apply timeout, not in a success.
    @Test
    void retryWhoseDeliveryNeverCompletes_endsInTheApplyTimeout() {
        start(shortApplyTimeout());
        commitTheSubmission();
        var retry = submit();

        assertHeld(retry);

        assertThat(retry.await(ANSWERED)).isEqualTo(applyTimeout());
    }

    /// Invariant: the retry of an attempt that timed out joins the same submission: one slot, applied once, and the retry gets
    /// that slot's results.
    @Test
    void retryAfterTheFirstAttemptTimedOut_getsTheResultsOfTheOneSlot() {
        start(shortApplyTimeout());
        var first = submit();
        var batch = submittedBatch();

        assertThat(first.await(ANSWERED)).as("CONTROL: the first attempt timed out").isEqualTo(applyTimeout());
        var retry = submit();

        assertThat(engine.pendingBatchCountForTesting()).as("the retry joined the pending batch").isEqualTo(1);
        decide(batch);
        stateMachine.releaseAll();

        assertThat(retry.await(ANSWERED).unwrap()).containsExactly("result:once");
        assertThat(stateMachine.appliedCommands).containsExactlyElementsOf(COMMANDS);
    }

    /// Commits the submission through a decided slot; its first attempt is acknowledged and nothing is held any more.
    private Batch<TestCommand> commitTheSubmission() {
        var first = submit();
        var batch = submittedBatch();

        decide(batch);
        stateMachine.releaseAll();
        assertThat(first.await(ANSWERED).isSuccess()).as("CONTROL: the first attempt is acknowledged").isTrue();

        return batch;
    }

    private Promise<List<Object>> submit() {
        Promise<List<Object>> answer = engine.apply(submission, COMMANDS);

        settle();

        return answer;
    }

    private void decide(Batch<TestCommand> batch) {
        engine.processDecision(new Decision<>(NODE_2, Phase.ZERO, StateValue.V1, batch));
        settle();
    }

    private void learnCommitted(Batch<TestCommand> batch) {
        learnCommitted(batch, SubmissionOutcome.applied());
    }

    private void learnCommitted(Batch<TestCommand> batch, SubmissionOutcome outcome) {
        engine.handleBatchCommitted(new BatchCommitted(NODE_2, batch.id(), batch.correlationIds(), outcome));
        settle();
    }

    private void settle() {
        engine.settleForTesting().await().unwrap();
    }

    private void assertHeld(Promise<?> answer) {
        assertThat(stateMachine.held).as("the answer was handed to completeAfterDelivery").hasSize(1);
        assertThat(answer.isResolved()).as("nothing is answered while the delivery is held").isFalse();
    }

    @SuppressWarnings("unchecked")
    private Batch<TestCommand> submittedBatch() {
        return network.getMessages()
                      .stream()
                      .filter(NewBatch.class::isInstance)
                      .map(message -> ((NewBatch<TestCommand>) message).batch())
                      .filter(batch -> batch.correlationIds().contains(submission))
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("CONTROL: the submitted batch was never broadcast"));
    }

    private static Object applied(Batch<TestCommand> batch) {
        return new ConsensusError.AlreadyCommitted(NODE_1, batch.id().id(), CommittedOutcome.APPLIED).result();
    }

    private static Object applyTimeout() {
        return new ConsensusError.ApplyTimeout(APPLY_TIMEOUT.millis()).result();
    }

    private static ProtocolConfig shortApplyTimeout() {
        var base = ProtocolConfig.testConfig();

        return new ProtocolConfig(base.cleanupInterval(),
                                  base.syncRetryInterval(),
                                  base.removeOlderThanPhases(),
                                  base.maxPendingBatches(),
                                  APPLY_TIMEOUT,
                                  base.decisionGapTimeout(),
                                  Option.none());
    }

    /// The three nodes are the admitted electorate: a `BatchCommitted` from any of them is trusted.
    private static final class ElectorateTopology extends TestTopologyManager {
        private ElectorateTopology() {
            super(NODE_1, 3);
        }

        @Override
        public boolean isConsensusMember(NodeId nodeId) {
            return Set.of(NODE_1, NODE_2, NODE_3).contains(nodeId);
        }
    }

    /// Holds every completion the engine hands over until the test releases or fails it.
    private static final class HoldingStateMachine extends PoisonStateMachine {
        private final List<Held<?>> held = new CopyOnWriteArrayList<>();

        @Override
        public <T> Unit completeAfterDelivery(Promise<T> promise, T value) {
            held.add(new Held<>(promise, value));

            return Unit.unit();
        }

        private void releaseAll() {
            held.forEach(Held::release);
            held.clear();
        }

        private void failAll(Cause cause) {
            held.forEach(entry -> entry.promise().fail(cause));
            held.clear();
        }
    }

    private record Held<T>(Promise<T> promise, T value) {
        private void release() {
            promise.succeed(value);
        }
    }

    private record RefusedByStamp(ULID stamp) implements SubmissionRefusal {
        @Override
        public String message() {
            return "refused by " + stamp;
        }

        @Override
        public long revision() {
            return 1L;
        }

        @Override
        public Option<ULID> stampToPass() {
            return Option.some(stamp);
        }
    }
}
