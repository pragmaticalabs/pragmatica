// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Currency;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #4459: every JDK value type a slice record may hold crosses a node's codec and arrives equal, edge values included.
class JdkValueCodecTest {
    private static final SliceCodec NODE = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    @ParameterizedTest
    @MethodSource("edgeValues")
    void roundTrip_edgeValue_arrivesEqual(Object value) {
        var buffer = Unpooled.buffer();

        NODE.write(buffer, value);
        assertThat((Object) NODE.read(buffer)).isEqualTo(value);
        assertThat(buffer.readableBytes()).isZero();
    }

    /// A locale whose language tag reads back as another locale is refused where it is written.
    @Test
    void write_localeTheLanguageTagCannotCarry_isRefused() {
        var norwegianNynorsk = Locale.of("no", "NO", "NY");

        assertThatThrownBy(() -> NODE.write(Unpooled.buffer(),
                                            norwegianNynorsk)).isInstanceOf(IllegalArgumentException.class)
                          .hasMessageContaining("language tag");
    }

    static Stream<Object> edgeValues() {
        var warsaw = ZoneId.of("Europe/Warsaw");
        var overlap = LocalDateTime.of(2026, 10, 25, 2, 30);
        var huge = BigInteger.ONE.shiftLeft(200);

        return Stream.of(new UUID(0, 0),
                         new UUID(-1, -1),
                         URI.create(""),
                         URI.create("https://user@host:8443/p%20a?q=1#f"),
                         BigInteger.ZERO,
                         BigInteger.ONE.negate(),
                         huge,
                         huge.negate(),
                         LocalDate.MIN,
                         LocalDate.MAX,
                         LocalTime.MIN,
                         LocalTime.MAX,
                         LocalDateTime.MIN,
                         LocalDateTime.MAX,
                         ZoneOffset.MIN,
                         ZoneOffset.MAX,
                         ZoneOffset.UTC,
                         warsaw,
                         ZoneId.of("UTC"),
                         ZoneId.of("GMT+02:00"),
                         OffsetDateTime.MIN,
                         OffsetDateTime.MAX,
                         ZonedDateTime.of(overlap, warsaw).withEarlierOffsetAtOverlap(),
                         ZonedDateTime.of(overlap, warsaw).withLaterOffsetAtOverlap(),
                         ZonedDateTime.of(LocalDateTime.MAX, ZoneOffset.MIN),
                         Duration.ofSeconds(Long.MIN_VALUE),
                         Duration.ofSeconds(Long.MAX_VALUE, 999_999_999),
                         Duration.ofMillis(-1),
                         Period.ZERO,
                         Period.of(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE),
                         Period.of(Integer.MAX_VALUE, -1, 40),
                         Locale.ROOT,
                         Locale.of("pl", "PL"),
                         Locale.forLanguageTag("sr-Latn-RS"),
                         Locale.forLanguageTag("th-TH-u-nu-thai"),
                         Currency.getInstance("EUR"),
                         Currency.getInstance("JPY"));
    }
}
