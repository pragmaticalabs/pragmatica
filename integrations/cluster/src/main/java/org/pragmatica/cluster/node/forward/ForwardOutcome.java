// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node.forward;

import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.lang.Cause;
import org.pragmatica.serialization.Codec;


/// What a core reports about the commands forwarded to it.
@Codec
public enum ForwardOutcome {
    /// This attempt was applied and its results travel with the answer.
    APPLIED,
    /// The core refused this attempt before proposing it. This says nothing about an earlier attempt under the same submission id.
    NOT_APPLIED,
    /// The core failed without proof that this attempt was not applied. Also the wire sentinel (#964): an ordinal this node cannot name decodes
    /// here. Must stay LAST.
    UNKNOWN;
    /// The outcome behind a failed apply on the core. Any cause that is not a [ConsensusError] is [#UNKNOWN].
    static ForwardOutcome forwardOutcome(Cause cause) {
        return cause instanceof ConsensusError error
               ? consensusOutcome(error)
               : UNKNOWN;
    }
    /// Exhaustive on purpose: a new [ConsensusError] must be classified here before it compiles. [#NOT_APPLIED] is only for causes raised
    /// before the proposal and nowhere else. [ConsensusError.NodeInactive] is not one of them: `RabiaEngine` refuses a submission with it, and
    /// also fails with it every batch still awaiting a decision when it stops or resets.
    private static ForwardOutcome consensusOutcome(ConsensusError error) {
        return switch (error) {
            case ConsensusError.CommandBatchIsEmpty _, ConsensusError.QuorumPaused _, ConsensusError.BackpressureExceeded _, ConsensusError.SubmissionIdUnsupported _ -> NOT_APPLIED;
            case ConsensusError.AlreadyCommitted _, ConsensusError.CommittedOutcomeUnknown _, ConsensusError.NodeInactive _, ConsensusError.NodeIsObserver _, ConsensusError.ApplyTimeout _, ConsensusError.SnapshotOutcomeUnknown _, ConsensusError.SnapshotFailed _, ConsensusError.RestoreFailed _, ConsensusError.WireGenerationRefused _, ConsensusError.LabelAgreementRefused _ -> UNKNOWN;
        };
    }
}
