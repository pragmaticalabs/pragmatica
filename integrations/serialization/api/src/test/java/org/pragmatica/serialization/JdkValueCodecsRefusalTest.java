package org.pragmatica.serialization;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// #4459: a JDK value arrives equal or the codec refuses it: unfit values at the writer, unfit bytes at the reader.
class JdkValueCodecsRefusalTest {
    private final SliceCodec codec = FrameworkCodecs.frameworkCodecs();

    /// Tags and layouts are those pinned by [JdkValueCodecsLayoutTest].
    private static ByteBuf frame(int tag, Consumer<ByteBuf> body) {
        var buffer = Unpooled.buffer();

        SliceCodec.writeCompact(buffer, tag);
        body.accept(buffer);

        return buffer;
    }

    private static void text(ByteBuf buf, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);

        SliceCodec.writeCompact(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    private <T extends Throwable> void assertReadRefused(ByteBuf buffer, Class<T> type, String message) {
        var thrown = assertThrows(type, () -> codec.read(buffer));

        assertTrue(thrown.getMessage().contains(message),
                   thrown.getMessage());
    }

    private void assertWriteRefused(Object value) {
        assertThrows(IllegalArgumentException.class,
                     () -> codec.write(Unpooled.buffer(), value),
                     value.toString());
    }

    private void assertArrivesEqual(Object value) {
        var buffer = Unpooled.buffer();

        codec.write(buffer, value);
        assertEquals(value, codec.<Object> read(buffer));
    }

    /// `String` and `InetSocketAddress` (which arrives unresolved) are neither. UTF-8 has no unpaired surrogate, so a
    /// `String` holding one arrives with `?`.
    @Test
    void roundTrip_string_changesOnlyUnpairedSurrogates() {
        var buffer = Unpooled.buffer();

        codec.write(buffer, "a\uD800b\uDC00");
        assertEquals("a?b?", codec.<Object> read(buffer));
        assertArrivesEqual("za\u017C\u00F3\u0142\u0107 \uD83D\uDE00 \u0000\uFEFF");
    }

    /// A relativized path with a colon reads back as a scheme.
    @Test
    void write_uriThatReadsBackWithAScheme_isRefused() {
        var base = URI.create("http://h/a/");

        assertWriteRefused(base.relativize(URI.create("http://h/a/b:c")));
        assertWriteRefused(base.relativize(URI.create("http://h/a/1:c")));
    }

    /// UTF-8 carries an unpaired surrogate as `?`, which starts a query.
    @Test
    void write_uriWithAnUnpairedSurrogate_isRefused() {
        assertWriteRefused(URI.create("http://h/\uD800"));
    }

    @Test
    void uriRefusals_doNotQuoteTheUri() {
        var readBackDiffers = URI.create("http://user:secret@h/\uD800");
        var doesNotParse = URI.create("http://h/a/").relativize(URI.create("http://h/a/1:secret"));
        var received = Unpooled.buffer();

        codec.write(received, URI.create("http://user:secret@h/x"));
        received.setByte(received.writerIndex() - 1, ' ');
        assertNotQuoted(() -> codec.write(Unpooled.buffer(), readBackDiffers));
        assertNotQuoted(() -> codec.write(Unpooled.buffer(), doesNotParse));
        assertNotQuoted(() -> codec.<Object> read(received));
    }

    private static void assertNotQuoted(Executable refused) {
        var refusal = assertThrows(IllegalArgumentException.class, refused);

        assertFalse(refusal.getMessage().contains("secret"),
                    refusal.getMessage());
        assertNull(refusal.getCause());
    }

    @Test
    void read_textThatIsNotALanguageTag_isRefused() {
        for (var tag : List.of("!!!", "pl_PL", "en-US-!!garbage", "", "EN-us")) {
            assertReadRefused(frame(3362, buf -> text(buf, tag)), IllegalArgumentException.class, "language tag");
        }
    }

    @Test
    void roundTrip_everyLocaleTheTagCarries_isEqual() {
        Arrays.stream(Locale.getAvailableLocales())
              .filter(locale -> Locale.forLanguageTag(locale.toLanguageTag()).equals(locale))
              .forEach(this::assertArrivesEqual);
    }

    @Test
    void read_zoneSpellingNoWriterSends_isRefused() {
        for (var id : List.of("+2", "UTC+2", "GMT+2")) {
            assertReadRefused(frame(3359, buf -> text(buf, id)), IllegalArgumentException.class, "is not the id of zone");
        }
    }

    @Test
    void roundTrip_everyAvailableZone_isEqual() {
        ZoneId.getAvailableZoneIds().stream().map(ZoneId::of).forEach(this::assertArrivesEqual);
    }

    @Test
    void read_bigIntegerLengthTheFrameDoesNotHold_isRefused() {
        for (var length : new int[]{0, 2, Integer.MAX_VALUE, -1}) {
            assertReadRefused(frame(3352, buf -> bigIntegerBody(buf, length)),
                              IllegalArgumentException.class,
                              "BigInteger length");
        }
    }

    private static void bigIntegerBody(ByteBuf buf, int length) {
        SliceCodec.writeCompact(buf, length);
        buf.writeByte(1);
    }

    private static void durationBody(ByteBuf buf, int nano) {
        buf.writeLong(1L).writeInt(nano);
    }

    @Test
    void read_durationNanoOutsideASecond_isRefused() {
        for (var nano : new int[]{ - 1, 1_000_000_000}) {
            assertReadRefused(frame(3360, buf -> durationBody(buf, nano)),
                              IllegalArgumentException.class,
                              "Duration nano");
        }
    }

    /// The control for the two guards above: the values just inside them are read.
    @Test
    void read_valuesAtTheGuardBounds_areAccepted() {
        assertEquals(Duration.ofSeconds(1, 999_999_999),
                     codec.<Object> read(frame(3360, buf -> durationBody(buf, 999_999_999))));
        assertEquals(BigInteger.ONE, codec.<Object> read(frame(3352, buf -> bigIntegerBody(buf, 1))));
    }

    /// Warsaw is at +01:00 in January; a frame that says +10:00 is refused, not moved to another instant.
    @Test
    void read_zonedDateTimeOffsetTheZoneDoesNotAllow_isRefused() {
        var winter = LocalDateTime.of(2026, 1, 15, 12, 0);
        var valid = Unpooled.buffer();

        codec.write(valid,
                    ZonedDateTime.of(winter, ZoneId.of("Europe/Warsaw")));
        var offsetAt = valid.writerIndex() - "Europe/Warsaw".length() - 1 - Integer.BYTES;

        assertEquals(ZoneOffset.ofHours(1).getTotalSeconds(),
                     valid.getInt(offsetAt));
        valid.setInt(offsetAt,
                     ZoneOffset.ofHours(10).getTotalSeconds());
        assertReadRefused(valid, DateTimeException.class, "not valid for");
    }

    /// The two strings are distinct where they are sent and both arrive as `a?`, so the reader would hold one element.
    @Test
    void read_setWhoseElementsArriveAsOne_isRefusedWithBothCounts() {
        var buffer = Unpooled.buffer();

        codec.write(buffer, Set.of("a\uD800", "a\uDC00"));
        assertReadRefused(buffer, IllegalArgumentException.class, "Set announced 2 elements, 1 distinct arrived");
    }

    @Test
    void read_mapWhoseKeysArriveAsOne_isRefusedWithBothCounts() {
        var buffer = Unpooled.buffer();

        codec.write(buffer, Map.of("a\uD800", 1, "a\uDC00", 2));
        assertReadRefused(buffer, IllegalArgumentException.class, "Map announced 2 keys, 1 distinct arrived");
    }
}
