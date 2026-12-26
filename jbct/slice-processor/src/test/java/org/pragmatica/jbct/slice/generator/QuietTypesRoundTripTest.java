// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.vo.Money;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SliceCodec.TypeCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;


/// #4459: the build is quiet about a type only if what arrives equals what was sent. The list is the processor's own
/// ([RuntimeCodecs]): a type added to it fails here until a sample of it is given.
class QuietTypesRoundTripTest {
    /// A `Result` failure carries a cause, whose codec the node supplies; this one stands in for it.
    record Refused(String reason) implements Cause {
        @Override
        public String message() {
            return reason;
        }
    }

    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                  List.of(refusedCodec()));

    private static final LocalDateTime MOMENT = LocalDateTime.of(2026, 10, 25, 2, 30, 15, 7);

    private static final Map<String, Object> SAMPLES = Map.ofEntries(entry("org.pragmatica.lang.Unit", Unit.unit()),
                                                                     entry("org.pragmatica.lang.Option.None",
                                                                           Option.none()),
                                                                     entry("org.pragmatica.lang.Option.Some",
                                                                           Option.some("a")),
                                                                     entry("org.pragmatica.lang.Result.Success",
                                                                           Result.success("a")),
                                                                     entry("org.pragmatica.lang.Result.Failure",
                                                                           new Refused("a").result()),
                                                                     entry("java.lang.Boolean", Boolean.TRUE),
                                                                     entry("java.lang.Byte", (byte) - 1),
                                                                     entry("java.lang.Short", (short) - 2),
                                                                     entry("java.lang.Character", '\u017C'),
                                                                     entry("java.lang.Integer", -3),
                                                                     entry("java.lang.Long", -4L),
                                                                     entry("java.lang.Float", -0.0f),
                                                                     entry("java.lang.Double", Double.NaN),
                                                                     entry("java.lang.String",
                                                                           "za\u017C\u00F3\u0142\u0107 \uD83D\uDE00"),
                                                                     entry("java.time.Instant",
                                                                           Instant.ofEpochSecond(-1, 1)),
                                                                     entry("java.math.BigDecimal",
                                                                           new BigDecimal("1.50")),
                                                                     entry("java.util.List", List.of("a", "b")),
                                                                     entry("java.util.Set", Set.of("a", "b")),
                                                                     entry("java.util.Map", Map.of("a", 1, "b", 2)),
                                                                     entry("byte[]", new byte[]{1, -1}),
                                                                     entry("java.util.UUID", new UUID(-1, 1)),
                                                                     entry("java.net.URI",
                                                                           URI.create("https://h:8443/p%20a?q=1#f")),
                                                                     entry("java.math.BigInteger",
                                                                           BigInteger.ONE.shiftLeft(200)),
                                                                     entry("java.time.LocalDate", MOMENT.toLocalDate()),
                                                                     entry("java.time.LocalTime", MOMENT.toLocalTime()),
                                                                     entry("java.time.LocalDateTime", MOMENT),
                                                                     entry("java.time.ZoneOffset",
                                                                           ZoneOffset.ofHours(-3)),
                                                                     entry("java.time.ZoneId",
                                                                           ZoneId.of("Europe/Warsaw")),
                                                                     entry("java.time.OffsetDateTime",
                                                                           MOMENT.atOffset(ZoneOffset.ofHours(2))),
                                                                     entry("java.time.ZonedDateTime",
                                                                           MOMENT.atZone(ZoneId.of("Europe/Warsaw"))),
                                                                     entry("java.time.Duration", Duration.ofMillis(-1)),
                                                                     entry("java.time.Period", Period.of(1, -2, 3)),
                                                                     entry("java.util.Locale",
                                                                           Locale.forLanguageTag("sr-Latn-RS")),
                                                                     entry("java.util.Currency",
                                                                           Currency.getInstance("EUR")),
                                                                     entry("org.pragmatica.lang.vo.Currency", coreEuro()),
                                                                     entry("org.pragmatica.lang.vo.Money",
                                                                           Money.money(new BigDecimal("10.50"),
                                                                                       coreEuro()).unwrap()));

    /// Named in full: the simple name is taken by the JDK `Currency` this test also samples.
    private static org.pragmatica.lang.vo.Currency coreEuro() {
        return org.pragmatica.lang.vo.Currency.currency("EUR")
                                              .unwrap();
    }

    static Stream<String> quietTypes() {
        return RuntimeCodecs.registered()
                            .stream()
                            .sorted();
    }

    @ParameterizedTest
    @MethodSource("quietTypes")
    void roundTrip_quietType_arrivesEqual(String type) {
        var sent = SAMPLES.get(type);

        assertThat(sent).as("a quiet type needs a sample here: %s", type).isNotNull();
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, sent);
        assertThat((Object) CODEC.read(buffer)).isEqualTo(sent);
        assertThat(buffer.readableBytes()).isZero();
    }

    private static TypeCodec<Refused> refusedCodec() {
        return new TypeCodec<>(Refused.class,
                               SliceCodec.deterministicTag(Refused.class.getCanonicalName()),
                               (_, buf, value) -> SliceCodec.writeString(buf, value.reason()),
                               (_, buf) -> new Refused(SliceCodec.readString(buf)));
    }
}
