// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.roundTrip;

/// `StreamUid.mint` is a UUIDv7: version nibble 7, variant bits `10`, ordered by mint time.
class StreamUidTest {
    private static final long START_MILLIS = 1_700_000_000_000L;
    private static final int MINTS = 2_000;

    @Test
    void mint_setsVersion7AndVariant10_forEveryMint() {
        var random = RandomGenerator.of("L64X128MixRandom");
        var clock = Clock.fixed(Instant.ofEpochMilli(START_MILLIS), ZoneOffset.UTC);

        for (var i = 0; i < MINTS; i++) {
            var uid = StreamUid.mint(clock, random);

            assertThat((uid.high() >>> 12) & 0xF).as("version nibble").isEqualTo(7L);
            assertThat(uid.low() >>> 62).as("variant bits").isEqualTo(0b10L);
        }
    }

    @Test
    void mint_carriesTheClockMillisInTheHigh48Bits() {
        var clock = Clock.fixed(Instant.ofEpochMilli(START_MILLIS), ZoneOffset.UTC);

        assertThat(StreamUid.mint(clock, RandomGenerator.getDefault()).high() >>> 16).isEqualTo(START_MILLIS);
    }

    @Test
    void mint_isMonotonic_acrossCallsWithAnIncreasingClock() {
        var random = RandomGenerator.of("L64X128MixRandom");
        var previous = StreamUid.mint(Clock.fixed(Instant.ofEpochMilli(START_MILLIS), ZoneOffset.UTC), random);

        for (var i = 1; i < MINTS; i++) {
            var next = StreamUid.mint(Clock.fixed(Instant.ofEpochMilli(START_MILLIS + i), ZoneOffset.UTC), random);

            assertThat(next).as("mint %d", i).isGreaterThan(previous);
            previous = next;
        }
    }

    @Test
    void compareTo_ordersAsUnsigned() {
        assertThat(StreamUid.streamUid(-1L, 0L)).isGreaterThan(StreamUid.streamUid(1L, 0L));
        assertThat(StreamUid.streamUid(1L, -1L)).isGreaterThan(StreamUid.streamUid(1L, 1L));
    }

    @Test
    void codec_roundTripsAMintedUid() {
        var uid = StreamUid.mint(Clock.systemUTC(), RandomGenerator.getDefault());

        assertThat(roundTrip(uid)).isEqualTo(uid);
    }
}
