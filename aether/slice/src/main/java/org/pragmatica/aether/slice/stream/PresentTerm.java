// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Result.success;


/// The term of the owner epochs of one cluster incarnation (#2981), the [OwnerEpoch#term] every owner of that incarnation appends under:
///
/// `term = incarnation * 2^32 + (the first 32 bits of SHA-256 of incarnationId, unsigned)`
///
/// The id is hashed as its UTF-8 bytes, and digest bytes 0 to 3 are read big-endian. Two incarnations with different numbers never share a term.
/// Two with one number and different ids (two clusters restored from one backup) share one with a chance of 1 in 2^32 per pair, not never; the
/// order between their terms has no meaning.
public sealed interface PresentTerm {
    /// The first incarnation number that does not fit: from here on the product leaves the positive range of a `long`.
    long INCARNATION_LIMIT = 1L << 31;

    /// Why an incarnation has no term.
    sealed interface PresentTermError extends Cause {
        /// The incarnation number is not in `1 .. 2^31 - 1`. No retry changes it.
        record IncarnationOutOfRange(long incarnation, String message) implements PresentTermError, Cause.Terminal {
            static final Fn1<IncarnationOutOfRange, Long> FACTORY = Causes.forOneValue("Cluster incarnation %s has no owner epoch term: the number must be at least 1 and below 2^31",
                                                                                       IncarnationOutOfRange::new);

            static IncarnationOutOfRange incarnationOutOfRange(long incarnation) {
                return FACTORY.apply(incarnation);
            }
        }
    }

    /// The term of the committed incarnation. None while no incarnation is committed (the caller waits); a failure when the committed one has no
    /// term (waiting does not help).
    static Result<Option<Long>> presentTerm(KVStore<AetherKey, AetherValue> kvStore) {
        return kvStore.peekTyped(ClusterIncarnationKey.clusterIncarnationKey(),
                                 ClusterIncarnationValue.class)
                      .map(PresentTerm::someTerm)
                      .or(success(none()));
    }

    private static Result<Option<Long>> someTerm(ClusterIncarnationValue committed) {
        return termOf(committed).map(Option::some);
    }

    /// The term of one incarnation, for a caller that holds the value it must judge by, such as the one a backup document carries.
    static Result<Long> termOf(ClusterIncarnationValue incarnation) {
        return checkedNumber(incarnation.incarnation()).mapWith(_ -> idBits(incarnation.incarnationId()),
                                                                PresentTerm::combined);
    }

    private static long combined(long number, long idBits) {
        return (number << 32) | idBits;
    }

    private static Result<Long> checkedNumber(long number) {
        return Verify.ensure(number,
                             Verify.Is::between,
                             ClusterIncarnationValue.GENESIS,
                             INCARNATION_LIMIT - 1,
                             PresentTermError.IncarnationOutOfRange.FACTORY);
    }

    private static Result<Long> idBits(String incarnationId) {
        return Result.lift(Causes::fromThrowable,
                           () -> MessageDigest.getInstance("SHA-256").digest(incarnationId.getBytes(StandardCharsets.UTF_8)))
                     .map(PresentTerm::firstBits);
    }

    private static long firstBits(byte[] digest) {
        return Integer.toUnsignedLong(ByteBuffer.wrap(digest).getInt());
    }

    record unused() implements PresentTerm {}
}
