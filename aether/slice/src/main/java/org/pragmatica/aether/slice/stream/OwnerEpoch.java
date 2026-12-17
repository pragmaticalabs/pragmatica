// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// The fence every stream ownership comparison uses: `(term, seq)`, ordered by term and then by seq (streams spec 3.1).
///
/// I-9, no sentinel epoch: both components are at least 1, so `(0, 0)` and every other "no owner yet" placeholder is
/// unrepresentable. The ONE enforcer is the canonical constructor, because the generated codec's `readBody` rebuilds
/// the record through `new OwnerEpoch(term, seq)` (`BinaryBodyEmitter.readRecordBody`): a check anywhere else would be
/// skipped by a decoded wire value. [#ownerEpoch] reports the same two checks as a typed [Cause] instead of a throw.
@Codec
public record OwnerEpoch(long term, long seq) implements Comparable<OwnerEpoch> {
    private static final Cause TERM_BELOW_ONE = Causes.cause("Owner epoch term must be at least 1");
    private static final Cause SEQ_BELOW_ONE = Causes.cause("Owner epoch seq must be at least 1");

    /// Refuses at the codec decode path as well: the canonical constructor is the one enforcer (see the type).
    public OwnerEpoch {
        term = checkedTerm(term).fold(OwnerEpoch::refuse, value -> value);
        seq = checkedSeq(seq).fold(OwnerEpoch::refuse, value -> value);
    }

    public static Result<OwnerEpoch> ownerEpoch(long term, long seq) {
        return Result.all(checkedTerm(term),
                          checkedSeq(seq))
                     .map(OwnerEpoch::new);
    }

    @Override
    public int compareTo(OwnerEpoch other) {
        var byTerm = Long.compare(term, other.term);

        return byTerm != 0
               ? byTerm
               : Long.compare(seq, other.seq);
    }

    @Override
    public String toString() {
        return term + ":" + seq;
    }

    private static Result<Long> checkedTerm(long term) {
        return Verify.ensure(term, Verify.Is::greaterThanOrEqualTo, 1L, TERM_BELOW_ONE);
    }

    private static Result<Long> checkedSeq(long seq) {
        return Verify.ensure(seq, Verify.Is::greaterThanOrEqualTo, 1L, SEQ_BELOW_ONE);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static long refuse(Cause cause) {
        throw new IllegalArgumentException(cause.message());
    }
}
