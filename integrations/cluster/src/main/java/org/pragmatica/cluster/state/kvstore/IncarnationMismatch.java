// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;
import org.pragmatica.utility.ULID;


/// A core refused a forwarded submission because the submitter decided it under another cluster incarnation than the core's committed one
/// (#4334): a worker can outlive its cluster and still send a write decided from its state. Nothing of it was submitted. Terminal, because the
/// submission keeps its tag in every retry; the submitter waits until its mirror holds the core's incarnation, reads again and submits anew.
/// `revision` is the core's own at the refusal.
@Codec
public record IncarnationMismatch(IncarnationTag submissionTag, IncarnationTag coreTag, long revision, String message) implements SubmissionRefusal {
    static final Fn3<IncarnationMismatch, IncarnationTag, IncarnationTag, Long> FACTORY = Causes.forThreeValues("Submission was decided under %s, the core is at %s (refused at revision %d)",
                                                                                                                IncarnationMismatch::new);

    public static IncarnationMismatch incarnationMismatch(IncarnationTag submissionTag,
                                                          IncarnationTag coreTag,
                                                          long revision) {
        return FACTORY.apply(submissionTag, coreTag, revision);
    }

    /// Admits a submission only under the core's own tag. By equality, not [IncarnationTag#matches]: before the first incarnation is committed
    /// both tags are [IncarnationTag#NONE], and the submission is admitted.
    public static Result<Unit> requireSameIncarnation(IncarnationTag submissionTag,
                                                      IncarnationTag coreTag,
                                                      long revision) {
        return submissionTag.equals(coreTag)
               ? Result.unitResult()
               : incarnationMismatch(submissionTag, coreTag, revision).result();
    }

    /// No stamp decided, so none passes.
    @Override
    public Option<ULID> stampToPass() {
        return Option.none();
    }
}
