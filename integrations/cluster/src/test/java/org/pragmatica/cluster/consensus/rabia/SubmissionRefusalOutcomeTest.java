// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.consensus.rabia.infrastructure.TestCluster;
import org.pragmatica.cluster.consensus.rabia.infrastructure.TestCluster.StringKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.Phase;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2;
import org.pragmatica.consensus.rabia.StateValue;
import org.pragmatica.consensus.rabia.SubmissionOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.utility.ULID;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: what the caller of a refused submission is told, on the node that applied its slot and on one that skipped it. The node under
/// test is cut off from the others, so its slots are decided only by the messages a test hands to it.
class SubmissionRefusalOutcomeTest {
    private static final StringKey KEY = StringKey.key("k");

    private NodeId node;
    private NodeId peer;
    private TestCluster cluster;
    private RabiaEngine<KVCommand<StringKey>> engine;
    private CorrelationId older;
    private CorrelationId newer;
    private Phase next;

    @BeforeEach
    void setUp() {
        cluster = new TestCluster(3);
        node = cluster.ids().getFirst();
        peer = cluster.ids().getLast();
        engine = cluster.engines().get(node);
        cluster.awaitStart();
        cluster.submitAndWait(node, put("first"));
        cluster.network().createPartition(List.of(node), cluster.ids().subList(1, 3));
        next = lastPhaseSeen().successor();
        older = engine.submissionIds().next();
        newer = engine.submissionIds().next();
    }

    @AfterEach
    void tearDown() {
        Promise.allOf(cluster.engines().values().stream().map(RabiaEngine::stop).toList()).await(timeSpan(10).seconds());
    }

    @Test
    void heldSubmission_decidedAfterANewerWrite_failsItsCallerWithStaleSubmission() {
        var refusal = refusalOfTheHeldSubmission();

        assertThat(refusal).isInstanceOf(StaleSubmission.class);
        assertThat(((StaleSubmission) refusal).refusingStamp()).isEqualTo(stamp(newer).encoded());
        assertThat(cluster.stores().get(node).snapshot()).containsEntry(KEY, "newer");
    }

    @Test
    void retryOfARefusedSubmission_getsTheSameRefusal() {
        var refusal = refusalOfTheHeldSubmission();

        assertThat(causeOf(submit(older, "older"))).isEqualTo(refusal);
        assertThat(cluster.stores().get(node).snapshot()).containsEntry(KEY, "newer");
    }

    /// The node skipped the slot, so it learns the refusal only from the peer that holds it.
    @Test
    void batchCommittedWithARefusal_failsTheWaitingCallerAndItsRetry_withThatRefusal() {
        var refusal = StaleSubmission.staleSubmission(KEY, stamp(newer), 7L);
        var waiting = submit(older, "older");

        cluster.deliver(node, new BatchCommitted(peer, batch(older, "older").id(), List.of(older), SubmissionOutcome.refused(refusal)));

        assertThat(causeOf(waiting)).isEqualTo(refusal);
        assertThat(causeOf(submit(older, "older"))).isEqualTo(refusal);
        assertThat(ConsensusError.confirmsApplied(refusal)).isFalse();
        assertThat(cluster.stores().get(node).snapshot()).containsEntry(KEY, "first");
    }

    /// The older submission waits here while the newer one takes the next slot; then the older one is decided.
    private Cause refusalOfTheHeldSubmission() {
        var waiting = submit(older, "older");

        cluster.deliver(node, new Decision<>(peer, next, StateValue.V1, batch(newer, "newer")));
        cluster.deliver(node, new Decision<>(peer, next.successor(), StateValue.V1, batch(older, "older")));

        return causeOf(waiting);
    }

    private Promise<List<Object>> submit(CorrelationId submission, String value) {
        return engine.apply(submission, List.of(put(value)));
    }

    private Batch<KVCommand<StringKey>> batch(CorrelationId submission, String value) {
        return cluster.stores().get(node).createBatch(submission, List.of(put(value)));
    }

    private static Cause causeOf(Promise<List<Object>> answer) {
        return answer.await(timeSpan(10).seconds())
                     .fold(cause -> cause, results -> {
                         throw new AssertionError("reported as applied: " + results);
                     });
    }

    private Phase lastPhaseSeen() {
        return cluster.deliveredTo(node)
                      .stream()
                      .flatMap(SubmissionRefusalOutcomeTest::phaseOf)
                      .max(Comparator.naturalOrder())
                      .orElseThrow();
    }

    private static Stream<Phase> phaseOf(RabiaProtocolMessage message) {
        return switch (message) {
            case Propose<?> propose -> Stream.of(propose.phase());
            case VoteRound1 vote -> Stream.of(vote.phase());
            case VoteRound2 vote -> Stream.of(vote.phase());
            case Decision<?> decision -> Stream.of(decision.phase());
            default -> Stream.empty();
        };
    }

    private static ULID stamp(CorrelationId submission) {
        return submission.stamp().unwrap();
    }

    private static KVCommand<StringKey> put(String value) {
        return new KVCommand.Put<>(KEY, value);
    }
}
