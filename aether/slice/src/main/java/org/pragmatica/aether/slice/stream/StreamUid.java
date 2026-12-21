// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.time.Clock;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.random.RandomGenerator;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// A stream's identity, a 128-bit value ordered as an unsigned number (streams spec 3.1). [#mint] builds a UUIDv7: the
/// high 48 bits are the clock's epoch milliseconds, then version 7, then random bits, then variant `10`, then random bits,
/// so uids minted at increasing clock readings order by mint time. Any other 128-bit value is a valid uid (a decoded one
/// was minted elsewhere), so there is no validation here.
@Codec
public record StreamUid(long high, long low) implements Comparable<StreamUid> {
    private static final long TIME_MASK = 0xFFFF_FFFF_FFFFL;
    private static final long VERSION_7 = 0x7000L;
    private static final long RANDOM_A_MASK = 0x0FFFL;
    private static final long VARIANT_10 = 0x8000_0000_0000_0000L;
    private static final long RANDOM_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL;

    private static final Pattern CANONICAL = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private static final int HEX = 16;
    private static final Cause NOT_CANONICAL = Causes.cause("Not a canonical stream uid (8-4-4-4-12 lowercase hex)");

    public static StreamUid streamUid(long high, long low) {
        return new StreamUid(high, low);
    }

    /// The ONE text form of a uid (streams spec 4.2 and 3.2): the canonical 8-4-4-4-12 lowercase hex form of its 128 bits, 36 characters. The
    /// block anchor, the block refs and the stream KV keys all render it here, so they cannot disagree.
    public String text() {
        return new UUID(high, low).toString();
    }

    /// The inverse of [#text], and only of it: uppercase, a short form, a wrong length or a stray character is refused, so the one rendering of a
    /// uid is the only one a key parser accepts.
    public static Result<StreamUid> streamUid(String text) {
        return Result.lift(_ -> NOT_CANONICAL, () -> UUID.fromString(text))
                     .map(uuid -> new StreamUid(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits()));
    }

    private static String stripDashes(String text) {
        return text.replace("-", "");
    }

    private static Result<StreamUid> fromHex(String hex) {
        return Result.all(word(hex, 0), word(hex, 8), word(hex, 16), word(hex, 24)).map(StreamUid::join);
    }

    private static Result<Long> word(String hex, int from) {
        return Number.parseLong(hex.substring(from, from + 8), HEX);
    }

    private static StreamUid join(long highHigh, long highLow, long lowHigh, long lowLow) {
        return new StreamUid((highHigh << 32) | highLow, (lowHigh << 32) | lowLow);
    }

    /// A time-ordered UUIDv7 from `clock` and `random`; the version nibble is 7 and the variant bits are `10`.
    public static StreamUid mint(Clock clock, RandomGenerator random) {
        var millis = clock.millis() & TIME_MASK;
        var high = (millis << 16) | VERSION_7 | (random.nextLong() & RANDOM_A_MASK);
        var low = VARIANT_10 | (random.nextLong() & RANDOM_B_MASK);

        return new StreamUid(high, low);
    }

    @Override
    public int compareTo(StreamUid other) {
        var byHigh = Long.compareUnsigned(high, other.high);

        return byHigh != 0
               ? byHigh
               : Long.compareUnsigned(low, other.low);
    }
}
