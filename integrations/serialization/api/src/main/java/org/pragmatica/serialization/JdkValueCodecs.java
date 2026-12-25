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
import java.net.URISyntaxException;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.pragmatica.serialization.SliceCodec.TypeCodec;

import io.netty.buffer.ByteBuf;

import static org.pragmatica.serialization.SliceCodec.*;


/// Codecs of the JDK value types a slice may put into its records (#4459). They are part of [FrameworkCodecs], so every
/// node has them and the slice processor, which reads the framework registry, generates nothing for them.
/// `BigDecimal` and `Instant` are in [FrameworkCodecs] itself.
///
/// A value is decoded equal (`equals`) to the value that was written, or the codec refuses it loudly; it is never
/// silently replaced by a near value.
sealed interface JdkValueCodecs {
    record unused() implements JdkValueCodecs {}

    /// The `ZoneId` entry also serves `ZoneId`'s non-offset implementation; `ZoneOffset` has its own exact entry.
    static List<TypeCodec<?>> jdkValueCodecs() {
        return List.of(codec(UUID.class, JdkValueCodecs::writeUuid, JdkValueCodecs::readUuid),
                       codec(URI.class, JdkValueCodecs::writeUri, JdkValueCodecs::readUri),
                       codec(BigInteger.class, JdkValueCodecs::writeBigInteger, JdkValueCodecs::readBigInteger),
                       codec(LocalDate.class, JdkValueCodecs::writeLocalDate, JdkValueCodecs::readLocalDate),
                       codec(LocalTime.class, JdkValueCodecs::writeLocalTime, JdkValueCodecs::readLocalTime),
                       codec(LocalDateTime.class, JdkValueCodecs::writeLocalDateTime, JdkValueCodecs::readLocalDateTime),
                       codec(ZoneOffset.class, JdkValueCodecs::writeZoneOffset, JdkValueCodecs::readZoneOffset),
                       codec(ZoneId.class, JdkValueCodecs::writeZoneId, JdkValueCodecs::readZoneId),
                       codec(OffsetDateTime.class,
                             JdkValueCodecs::writeOffsetDateTime,
                             JdkValueCodecs::readOffsetDateTime),
                       codec(ZonedDateTime.class, JdkValueCodecs::writeZonedDateTime, JdkValueCodecs::readZonedDateTime),
                       codec(Duration.class, JdkValueCodecs::writeDuration, JdkValueCodecs::readDuration),
                       codec(Period.class, JdkValueCodecs::writePeriod, JdkValueCodecs::readPeriod),
                       codec(Locale.class, JdkValueCodecs::writeLocale, JdkValueCodecs::readLocale),
                       codec(Currency.class, JdkValueCodecs::writeCurrency, JdkValueCodecs::readCurrency));
    }

    /// The tag derives from the type's canonical name and is pinned in [SystemTags].
    private static <T> TypeCodec<T> codec(Class<T> type, BodyWriter<T> writer, BodyReader<T> reader) {
        return new TypeCodec<>(type,
                               deterministicTag(type.getCanonicalName()),
                               (_, buf, value) -> writer.write(buf, value),
                               (_, buf) -> reader.read(buf));
    }

    /// A body writer of a value that holds no nested encoded values, so it needs no codec.
    @FunctionalInterface
    interface BodyWriter<T> {
        void write(ByteBuf buf, T value);
    }

    @FunctionalInterface
    interface BodyReader<T> {
        T read(ByteBuf buf);
    }

    private static void writeUuid(ByteBuf buf, UUID value) {
        buf.writeLong(value.getMostSignificantBits());
        buf.writeLong(value.getLeastSignificantBits());
    }

    private static UUID readUuid(ByteBuf buf) {
        var high = buf.readLong();

        return new UUID(high, buf.readLong());
    }

    // A URI travels as its string, in UTF-8. A URI that the reader would not parse back equal from those bytes (a
    // relativized `b:c`, an unpaired surrogate) is refused at the writer, so it never arrives as a different URI.
    private static void writeUri(ByteBuf buf, URI value) {
        var text = value.toString();
        var carried = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        if (!parseUri(carried).equals(value)) {
            throw new IllegalArgumentException("URI has no string form that reads back equal");
        }

        writeString(buf, text);
    }

    private static URI readUri(ByteBuf buf) {
        return parseUri(readString(buf));
    }

    // A URI may carry user info, and both `URI.create` and `URISyntaxException` quote their input: the refusal keeps
    // the reason alone.
    private static URI parseUri(String text) {
        try {
            return new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URI does not parse: " + e.getReason());
        }
    }

    private static void writeBigInteger(ByteBuf buf, BigInteger value) {
        var bytes = value.toByteArray();

        writeCompact(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    // A corrupt length must not allocate more than the frame holds.
    private static BigInteger readBigInteger(ByteBuf buf) {
        var length = readCompact(buf);

        if (length < 1 || length > buf.readableBytes()) {
            throw new IllegalArgumentException("BigInteger length " + length
                                              + " is not in [1, " + buf.readableBytes()
                                              + "] bytes left in the frame");
        }

        var bytes = new byte[length];

        buf.readBytes(bytes);

        return new BigInteger(bytes);
    }

    private static void writeLocalDate(ByteBuf buf, LocalDate value) {
        buf.writeLong(value.toEpochDay());
    }

    private static LocalDate readLocalDate(ByteBuf buf) {
        return LocalDate.ofEpochDay(buf.readLong());
    }

    private static void writeLocalTime(ByteBuf buf, LocalTime value) {
        buf.writeLong(value.toNanoOfDay());
    }

    private static LocalTime readLocalTime(ByteBuf buf) {
        return LocalTime.ofNanoOfDay(buf.readLong());
    }

    private static void writeLocalDateTime(ByteBuf buf, LocalDateTime value) {
        writeLocalDate(buf, value.toLocalDate());
        writeLocalTime(buf, value.toLocalTime());
    }

    private static LocalDateTime readLocalDateTime(ByteBuf buf) {
        var date = readLocalDate(buf);

        return LocalDateTime.of(date, readLocalTime(buf));
    }

    private static void writeZoneOffset(ByteBuf buf, ZoneOffset value) {
        buf.writeInt(value.getTotalSeconds());
    }

    private static ZoneOffset readZoneOffset(ByteBuf buf) {
        return ZoneOffset.ofTotalSeconds(buf.readInt());
    }

    private static void writeZoneId(ByteBuf buf, ZoneId value) {
        writeString(buf, value.getId());
    }

    // `ZoneId.of` accepts spellings no writer sends (`UTC+2`, `+2`) and normalizes them; those are refused.
    private static ZoneId readZoneId(ByteBuf buf) {
        var id = readString(buf);
        var zone = ZoneId.of(id);

        if (!zone.getId().equals(id)) {
            throw new IllegalArgumentException("'" + id + "' is not the id of zone " + zone.getId());
        }

        return zone;
    }

    private static void writeOffsetDateTime(ByteBuf buf, OffsetDateTime value) {
        writeLocalDateTime(buf, value.toLocalDateTime());
        writeZoneOffset(buf, value.getOffset());
    }

    private static OffsetDateTime readOffsetDateTime(ByteBuf buf) {
        var local = readLocalDateTime(buf);

        return OffsetDateTime.of(local, readZoneOffset(buf));
    }

    private static void writeZonedDateTime(ByteBuf buf, ZonedDateTime value) {
        writeLocalDateTime(buf, value.toLocalDateTime());
        writeZoneOffset(buf, value.getOffset());
        writeZoneId(buf, value.getZone());
    }

    // The offset travels, so the later time of an overlap stays the later one. `ofStrict` refuses a local time and
    // offset that the reader's zone rules do not allow, instead of moving the value.
    private static ZonedDateTime readZonedDateTime(ByteBuf buf) {
        var local = readLocalDateTime(buf);
        var offset = readZoneOffset(buf);

        return ZonedDateTime.ofStrict(local, offset, readZoneId(buf));
    }

    private static void writeDuration(ByteBuf buf, Duration value) {
        buf.writeLong(value.getSeconds());
        buf.writeInt(value.getNano());
    }

    // A nano outside the range is refused instead of being carried into the seconds.
    private static Duration readDuration(ByteBuf buf) {
        var seconds = buf.readLong();
        var nano = buf.readInt();

        if (nano < 0 || nano > 999_999_999) {
            throw new IllegalArgumentException("Duration nano " + nano + " is outside [0, 999999999]");
        }

        return Duration.ofSeconds(seconds, nano);
    }

    private static void writePeriod(ByteBuf buf, Period value) {
        buf.writeInt(value.getYears());
        buf.writeInt(value.getMonths());
        buf.writeInt(value.getDays());
    }

    private static Period readPeriod(ByteBuf buf) {
        var years = buf.readInt();
        var months = buf.readInt();

        return Period.of(years, months, buf.readInt());
    }

    // A Locale travels as its language tag. A locale the tag cannot carry (built from parts that are not well formed)
    // is refused at the writer, so it never arrives as a different locale.
    private static void writeLocale(ByteBuf buf, Locale value) {
        var tag = value.toLanguageTag();

        if (!Locale.forLanguageTag(tag).equals(value)) {
            throw new IllegalArgumentException("Locale '" + value + "' has no language tag that reads back equal");
        }

        writeString(buf, tag);
    }

    // `forLanguageTag` drops what it cannot parse instead of failing, so a tag that is not the locale's own is refused.
    private static Locale readLocale(ByteBuf buf) {
        var tag = readString(buf);
        var locale = Locale.forLanguageTag(tag);

        if (!locale.toLanguageTag().equals(tag)) {
            throw new IllegalArgumentException("'" + tag + "' is not a well formed language tag");
        }

        return locale;
    }

    private static void writeCurrency(ByteBuf buf, Currency value) {
        writeString(buf, value.getCurrencyCode());
    }

    private static Currency readCurrency(ByteBuf buf) {
        return Currency.getInstance(readString(buf));
    }
}
