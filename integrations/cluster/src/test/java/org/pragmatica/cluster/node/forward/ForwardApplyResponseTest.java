// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.cluster.node.forward;

import java.util.List;
import java.util.stream.Stream;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.node.ForwardingError;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.RabiaCodecs;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// #4333: what a core answers to a forwarded submission reaches the worker as the same kind of answer. Every case goes
/// through the wire format.
class ForwardApplyResponseTest {
    private static final NodeId CORE = NodeId.nodeId("core-1").unwrap();
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                  Stream.of(ConsensusCodecs.CODECS, RabiaCodecs.CODECS, ForwardCodecs.CODECS)
                                                                        .<SliceCodec.TypeCodec<?>> flatMap(List::stream)
                                                                        .toList());

    @Test
    void results_arriveAsResults() {
        ForwardApplyResponse<String> response = ForwardApplyResponse.forwardApplyResponse(CORE, 1L, List.of("a", "b"));

        assertThat(overTheWire(response).answer()).isEqualTo(Result.success(List.of("a", "b")));
    }

    /// Invariant: "already committed, applied" arrives typed, and only it confirms the write.
    @Test
    void alreadyCommitted_arrivesTyped_andConfirmsTheWrite() {
        var committed = new ConsensusError.AlreadyCommitted(CORE, "batch-1", CommittedOutcome.APPLIED);

        assertThat(answerTo(committed)).isEqualTo(committed);
        assertThat(ConsensusError.confirmsApplied(answerTo(committed))).isTrue();
    }

    /// Invariant: an outcome nobody can name stays unknown at the worker.
    @Test
    void unknownOutcome_arrivesAsUnknown_andConfirmsNothing() {
        var unknown = new ConsensusError.CommittedOutcomeUnknown(CORE, "batch-1");
        var unnamed = new ConsensusError.AlreadyCommitted(CORE, "batch-1", CommittedOutcome.UNKNOWN);

        assertThat(answerTo(unknown)).isEqualTo(unknown);
        assertThat(answerTo(unnamed)).isEqualTo(unknown);
        assertThat(ConsensusError.confirmsApplied(answerTo(unknown))).isFalse();
    }

    /// Invariant: a plain error text is never read as applied, not even the text of an "already committed" cause.
    @Test
    void errorText_isNeverReadAsApplied() {
        var text = new ConsensusError.AlreadyCommitted(CORE, "batch-1", CommittedOutcome.APPLIED).message();

        assertUnknown(Causes.cause(text));
    }

    /// Invariant (C-RHA2-L2 am1): a failure that does not prove "never proposed" reaches the worker as unknown. NodeInactive is one: the
    /// engine also fails batches that await a decision with it.
    @Test
    void failureAfterThePossibleProposal_arrivesAsUnknown() {
        assertUnknown(new ConsensusError.ApplyTimeout(1));
        assertUnknown(new ConsensusError.SnapshotOutcomeUnknown(CORE, 7));
        assertUnknown(new ConsensusError.NodeInactive(CORE));
    }

    /// Invariant (C-RHA2-L2 am1): a refusal before the proposal reaches the worker as not applied, with the core's reason.
    @Test
    void refusalBeforeTheProposal_arrivesAsNotApplied() {
        assertThat(List.of(new ConsensusError.QuorumPaused(CORE),
                           new ConsensusError.BackpressureExceeded(2, 1),
                           new ConsensusError.CommandBatchIsEmpty(),
                           new ConsensusError.SubmissionIdUnsupported("node")))
            .allSatisfy(refusal -> assertThat(answerTo(refusal)).isEqualTo(ForwardingError.NotApplied.notApplied(CORE, refusal.message())));
    }

    /// Invariant: a response that reports an earlier commit is never a success, whatever else it holds.
    @Test
    void anOutcomeWithoutAnErrorText_isNotASuccess() {
        assertThat(CommittedOutcome.values()).allSatisfy(outcome -> assertThat(answerWithOnly(ForwardOutcome.APPLIED, Option.some(outcome)).isFailure()).isTrue());
    }

    /// Invariant: without a reported commit only the APPLIED verdict is a success, even when the core gave no reason.
    @Test
    void onlyTheAppliedVerdict_isASuccess() {
        assertThat(ForwardOutcome.values()).allSatisfy(verdict -> assertThat(answerWithOnly(verdict, Option.none()).isSuccess()).isEqualTo(verdict == ForwardOutcome.APPLIED));
    }

    private static void assertUnknown(Cause reported) {
        var answer = answerTo(reported);

        assertThat(answer).isInstanceOf(ForwardingError.OutcomeUnknown.class);
        assertThat(answer.message()).contains(reported.message());
        assertThat(ConsensusError.confirmsApplied(answer)).isFalse();
    }

    private static Result<List<String>> answerWithOnly(ForwardOutcome verdict, Option<CommittedOutcome> outcome) {
        return overTheWire(new ForwardApplyResponse<>(CORE, 1L, List.of("a"), verdict, Option.none(), outcome, Option.none())).answer();
    }

    private static Cause answerTo(Cause cause) {
        ForwardApplyResponse<String> response = ForwardApplyResponse.forwardApplyResponse(CORE, 1L, cause);

        return overTheWire(response).answer().fold(received -> received, results -> Causes.cause("unexpected results " + results));
    }

    private static <R> ForwardApplyResponse<R> overTheWire(ForwardApplyResponse<R> response) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, response);
        ForwardApplyResponse<R> decoded = CODEC.read(buffer);

        assertThat(decoded).isEqualTo(response);

        return decoded;
    }
}
