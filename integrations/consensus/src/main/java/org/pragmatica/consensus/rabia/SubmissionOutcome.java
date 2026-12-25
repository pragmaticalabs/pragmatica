// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The outcome of a decided submission as it is kept and sent (#4334): the [CommittedOutcome] and, for a refused one, the refusal itself.
/// [#cause] is the only place that turns it into what a caller is told.
@Codec
public record SubmissionOutcome(CommittedOutcome kind, Option<SubmissionRefusal> refusal) {
    private static final SubmissionOutcome APPLIED = new SubmissionOutcome(CommittedOutcome.APPLIED, none());
    private static final SubmissionOutcome UNKNOWN = new SubmissionOutcome(CommittedOutcome.UNKNOWN, none());

    public static SubmissionOutcome applied() {
        return APPLIED;
    }

    public static SubmissionOutcome refused(SubmissionRefusal refusal) {
        return new SubmissionOutcome(CommittedOutcome.REFUSED, some(refusal));
    }

    public static SubmissionOutcome unknown() {
        return UNKNOWN;
    }

    /// The outcome of a batch the state machine did not apply. A cause that is not a [SubmissionRefusal] cannot be sent typed, so it is kept as
    /// unknown, which confirms nothing.
    static SubmissionOutcome notApplied(Cause cause) {
        return cause instanceof SubmissionRefusal refusal
               ? refused(refusal)
               : unknown();
    }

    /// What a caller of the submission is told when its results are not available: `node` is who reports it, `batchId` names the batch in the
    /// message. A refused submission fails with its refusal. A refused outcome that arrives without one is treated as unknown.
    public Cause cause(NodeId node, String batchId) {
        return switch (kind) {
            case APPLIED -> new ConsensusError.AlreadyCommitted(node, batchId, kind);
            case REFUSED -> refusal.<Cause> map(cause -> cause).or(() -> new ConsensusError.CommittedOutcomeUnknown(node,
                                                                                                                    batchId));
            case UNKNOWN -> new ConsensusError.CommittedOutcomeUnknown(node, batchId);
        };
    }
}
