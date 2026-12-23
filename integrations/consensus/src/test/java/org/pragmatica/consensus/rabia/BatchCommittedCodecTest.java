// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// #4333: the outcome a voter recorded reaches the proposer unchanged, and only "applied" ever confirms a write.
class BatchCommittedCodecTest {
    private static final NodeId NODE = NodeId.nodeId("node-1").unwrap();
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                  Stream.of(ConsensusCodecs.CODECS, RabiaCodecs.CODECS)
                                                                        .<SliceCodec.TypeCodec<?>> flatMap(List::stream)
                                                                        .toList());

    /// Invariant: the committed outcome a peer reports is the one it recorded.
    @ParameterizedTest
    @MethodSource("outcomes")
    void batchCommitted_roundTrips_withItsOutcome(SubmissionOutcome outcome) {
        var original = new BatchCommitted(NODE,
                                          Batch.Id.id("batch-1").unwrap(),
                                          List.of(CorrelationId.randomCorrelationId(), CorrelationId.randomCorrelationId()),
                                          outcome);
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, original);
        BatchCommitted decoded = CODEC.read(buffer);

        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.outcome()).isEqualTo(outcome);
    }

    /// The refusal itself is a type of the state machine's module; its round trip is tested there.
    private static Stream<SubmissionOutcome> outcomes() {
        return Stream.of(SubmissionOutcome.applied(), SubmissionOutcome.unknown(), new SubmissionOutcome(CommittedOutcome.REFUSED, Option.none()));
    }

    /// Invariant: a refused outcome is never read as applied, also when the refusal itself is missing (#4334).
    @Test
    void refusedOutcome_withoutARefusal_isUnknownToTheCaller() {
        var cause = new SubmissionOutcome(CommittedOutcome.REFUSED, Option.none()).cause(NODE, "batch-1");

        assertThat(cause).isEqualTo(new ConsensusError.CommittedOutcomeUnknown(NODE, "batch-1"));
    }

    /// Invariant: no caller is told success for a write whose application is not known.
    @Test
    void confirmsApplied_onlyForACommittedSubmissionKnownAsApplied() {
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.AlreadyCommitted(NODE, "batch-1", CommittedOutcome.APPLIED))).isTrue();
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.AlreadyCommitted(NODE, "batch-1", CommittedOutcome.UNKNOWN))).isFalse();
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.AlreadyCommitted(NODE, "batch-1", CommittedOutcome.REFUSED))).isFalse();
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.CommittedOutcomeUnknown(NODE, "batch-1"))).isFalse();
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.NodeInactive(NODE))).isFalse();
        assertThat(ConsensusError.confirmsApplied(new ConsensusError.ApplyTimeout(1))).isFalse();
    }
}
