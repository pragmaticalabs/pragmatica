/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.serialization;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;


/// The wire layout of the JDK value types (#4459): the tag, then the body bytes. The bodies are hand written, so no
/// reflective check can see them change; these rows do. Tags and layouts are restated as literals on purpose.
class JdkValueCodecsLayoutTest {
    private final SliceCodec codec = FrameworkCodecs.frameworkCodecs();

    private static final LocalDateTime LOCAL = LocalDateTime.of(LocalDate.ofEpochDay(7), LocalTime.ofNanoOfDay(9));

    private void assertLayout(Object value, int tag, Consumer<ByteBuf> body) {
        var actual = Unpooled.buffer();
        var expected = Unpooled.buffer();

        codec.write(actual, value);
        SliceCodec.writeCompact(expected, tag);
        body.accept(expected);
        assertEquals(expected, actual);
    }

    private static void text(ByteBuf buf, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);

        SliceCodec.writeCompact(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    private static void local(ByteBuf buf) {
        buf.writeLong(7L);
        buf.writeLong(9L);
    }

    @Test
    void uuid_layout_isHighThenLowLong() {
        assertLayout(new UUID(1L, 2L),
                     3350,
                     buf -> buf.writeLong(1L)
                               .writeLong(2L));
    }

    @Test
    void uri_layout_isItsString() {
        assertLayout(URI.create("https://a/b"), 3351, buf -> text(buf, "https://a/b"));
    }

    @Test
    void bigInteger_layout_isLengthPrefixedTwosComplementBytes() {
        assertLayout(BigInteger.valueOf(-256),
                     3352,
                     buf -> buf.writeByte(2)
                               .writeByte(0xFF)
                               .writeByte(0x00));
    }

    @Test
    void localDate_layout_isEpochDay() {
        assertLayout(LocalDate.ofEpochDay(-3), 3353, buf -> buf.writeLong(-3L));
    }

    @Test
    void localTime_layout_isNanoOfDay() {
        assertLayout(LocalTime.ofNanoOfDay(5), 3354, buf -> buf.writeLong(5L));
    }

    @Test
    void localDateTime_layout_isDateThenTime() {
        assertLayout(LOCAL, 3355, JdkValueCodecsLayoutTest::local);
    }

    @Test
    void offsetDateTime_layout_isLocalThenOffsetSeconds() {
        assertLayout(OffsetDateTime.of(LOCAL, ZoneOffset.ofTotalSeconds(-3600)),
                     3356,
                     buf -> {
                         local(buf);
                         buf.writeInt(-3600);
                     });
    }

    @Test
    void zonedDateTime_layout_isLocalThenOffsetSecondsThenZoneId() {
        assertLayout(ZonedDateTime.of(LOCAL, ZoneId.of("Europe/Warsaw")),
                     3357,
                     buf -> {
                         local(buf);
                         buf.writeInt(3600);
                         text(buf, "Europe/Warsaw");
                     });
    }

    @Test
    void zoneOffset_layout_isTotalSeconds() {
        assertLayout(ZoneOffset.ofTotalSeconds(-3600), 3358, buf -> buf.writeInt(-3600));
    }

    @Test
    void zoneId_layout_isItsId() {
        assertLayout(ZoneId.of("Europe/Warsaw"), 3359, buf -> text(buf, "Europe/Warsaw"));
    }

    @Test
    void duration_layout_isSecondsThenNano() {
        assertLayout(Duration.ofSeconds(-2, 3),
                     3360,
                     buf -> buf.writeLong(-2L)
                               .writeInt(3));
    }

    @Test
    void period_layout_isYearsMonthsDays() {
        assertLayout(Period.of(1, -2, 3),
                     3361,
                     buf -> buf.writeInt(1)
                               .writeInt(-2)
                               .writeInt(3));
    }

    @Test
    void locale_layout_isItsLanguageTag() {
        assertLayout(Locale.forLanguageTag("pl-PL"), 3362, buf -> text(buf, "pl-PL"));
    }

    @Test
    void currency_layout_isItsCode() {
        assertLayout(Currency.getInstance("PLN"), 3363, buf -> text(buf, "PLN"));
    }
}
