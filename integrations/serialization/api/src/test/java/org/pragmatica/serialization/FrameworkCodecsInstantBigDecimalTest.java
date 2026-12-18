/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `java.time.Instant` and `java.math.BigDecimal` on the wire (#4140).
///
/// Before #4140 `FrameworkCodecs` registered neither, and the slice generator answered by emitting a
/// self-dispatching entry for each (`codec.write(buf, val)` inside the codec of that very type), so a slice
/// payload carrying one overflowed the stack on its first write. These rows pin the framework codecs the
/// generator now defers to, and the byte layout they write.
class FrameworkCodecsInstantBigDecimalTest {
    /// The wire tags, restated as literals on purpose: a tag is a wire contract, so the test must not read it
    /// back from the constant it is checking.
    private static final int INSTANT_TAG = 190;
    private static final int BIG_DECIMAL_TAG = 191;

    private final SliceCodec codec = FrameworkCodecs.frameworkCodecs();

    /// The shape the slice generator emits for `OrderSlice.recentOrderTotal(Instant, BigDecimal, Long)`: a
    /// request record whose generated body is `codec.write(buf, component)` per component, in order.
    private record Quote(Instant since, BigDecimal minTotal, Long customerId) {}

    private static SliceCodec.TypeCodec<Quote> quoteCodec() {
        return new SliceCodec.TypeCodec<>(Quote.class,
                                          SliceCodec.deterministicTag("test.Quote"),
                                          (c, buf, val) -> writeQuote(c, buf, val),
                                          (c, buf) -> readQuote(c, buf));
    }

    private static void writeQuote(SliceCodec c, ByteBuf buf, Quote val) {
        c.write(buf, val.since());
        c.write(buf, val.minTotal());
        c.write(buf, val.customerId());
    }

    private static Quote readQuote(SliceCodec c, ByteBuf buf) {
        Instant since = c.read(buf);
        BigDecimal minTotal = c.read(buf);
        Long customerId = c.read(buf);

        return new Quote(since, minTotal, customerId);
    }

    /// The refusal must be the codec's own guard, not the missing-codec `IllegalArgumentException` that an
    /// unregistered type also raises: the message names the guard.
    private void assertRefused(ByteBuf buf, String messageStart) {
        var refusal = assertThrows(IllegalArgumentException.class, () -> codec.read(buf));

        assertTrue(refusal.getMessage().startsWith(messageStart),
                   "expected the codec's own refusal starting '" + messageStart + "' but got: " + refusal.getMessage());
    }

    private <T> T roundTrip(T value) {
        return codec.decode(codec.encode(value));
    }

    // --- Instant rows ---

    @Test
    void instant_roundTrips_epoch() {
        assertEquals(Instant.EPOCH, roundTrip(Instant.EPOCH));
    }

    @Test
    void instant_roundTrips_minAndMax() {
        assertEquals(Instant.MIN, roundTrip(Instant.MIN));
        assertEquals(Instant.MAX, roundTrip(Instant.MAX));
    }

    @Test
    void instant_roundTrips_negativeEpochWithNanos() {
        var value = Instant.ofEpochSecond(-1, 1);

        assertEquals(value, roundTrip(value));
        assertEquals(Instant.parse("1969-12-31T23:59:59.000000001Z"), roundTrip(value));
    }

    @Test
    void instant_roundTrips_fullNanoPrecision() {
        var value = Instant.parse("2026-04-20T10:00:00.123456789Z");

        assertEquals(value, roundTrip(value));
    }

    @Test
    void instant_layout_isTagThenEpochSecondLongThenNanoInt() {
        var buf = Unpooled.buffer();
        var value = Instant.ofEpochSecond(-5, 7);

        codec.write(buf, value);

        var expected = Unpooled.buffer();

        SliceCodec.writeCompact(expected, INSTANT_TAG);
        expected.writeLong(-5L);
        expected.writeInt(7);

        assertEquals(expected, buf);
        assertEquals(2 + Long.BYTES + Integer.BYTES, buf.readableBytes());
    }

    @Test
    void instant_read_refusesNanoOutsideOneSecond() {
        var buf = Unpooled.buffer();

        SliceCodec.writeCompact(buf, INSTANT_TAG);
        buf.writeLong(0L);
        buf.writeInt(1_000_000_000);

        assertRefused(buf, "Instant nano 1000000000");
    }

    @Test
    void instant_read_refusesNegativeNano() {
        var buf = Unpooled.buffer();

        SliceCodec.writeCompact(buf, INSTANT_TAG);
        buf.writeLong(0L);
        buf.writeInt(-1);

        assertRefused(buf, "Instant nano -1");
    }

    // --- BigDecimal rows ---

    @Test
    void bigDecimal_roundTrips_zero() {
        assertEquals(BigDecimal.ZERO, roundTrip(BigDecimal.ZERO));
    }

    @Test
    void bigDecimal_roundTrips_negative() {
        var value = new BigDecimal("-12345.6789");

        assertEquals(value, roundTrip(value));
    }

    @Test
    void bigDecimal_roundTrips_largePositiveAndNegativeScale() {
        var positive = new BigDecimal(BigInteger.valueOf(7), 1_000_000);
        var negative = new BigDecimal(BigInteger.valueOf(7), -1_000_000);

        assertEquals(positive, roundTrip(positive));
        assertEquals(negative, roundTrip(negative));
        assertEquals(1_000_000, roundTrip(positive).scale());
        assertEquals(-1_000_000, roundTrip(negative).scale());
    }

    @Test
    void bigDecimal_roundTrips_hugeUnscaledValue() {
        var unscaled = BigInteger.TWO.pow(100_000).subtract(BigInteger.ONE);
        var value = new BigDecimal(unscaled, 3);

        assertEquals(value, roundTrip(value));
        assertEquals(value, roundTrip(value.negate()).negate());
    }

    @Test
    void bigDecimal_keepsScale_soTrailingZerosStayDistinct() {
        var one = new BigDecimal("1.0");
        var oneHundredth = new BigDecimal("1.00");

        assertEquals(one, roundTrip(one));
        assertEquals(oneHundredth, roundTrip(oneHundredth));
        assertEquals(1, roundTrip(one).scale());
        assertEquals(2, roundTrip(oneHundredth).scale());
        assertTrue(!roundTrip(one).equals(roundTrip(oneHundredth)), "1.0 and 1.00 must not collapse to one value");
    }

    @Test
    void bigDecimal_layout_isTagThenScaleIntThenLengthPrefixedTwosComplementBytes() {
        var buf = Unpooled.buffer();
        var value = new BigDecimal(BigInteger.valueOf(-256), 2);

        codec.write(buf, value);

        var expected = Unpooled.buffer();
        var unscaled = BigInteger.valueOf(-256).toByteArray();

        SliceCodec.writeCompact(expected, BIG_DECIMAL_TAG);
        expected.writeInt(2);
        SliceCodec.writeCompact(expected, unscaled.length);
        expected.writeBytes(unscaled);

        assertEquals(expected, buf);
        assertArrayEquals(new byte[] {(byte) 0xFF, 0x00}, unscaled);
    }

    @Test
    void bigDecimal_read_refusesZeroLengthUnscaledBytes() {
        var buf = Unpooled.buffer();

        SliceCodec.writeCompact(buf, BIG_DECIMAL_TAG);
        buf.writeInt(0);
        SliceCodec.writeCompact(buf, 0);

        assertRefused(buf, "BigDecimal unscaled length 0");
    }

    @Test
    void bigDecimal_read_refusesLengthBeyondTheFrame() {
        var buf = Unpooled.buffer();

        SliceCodec.writeCompact(buf, BIG_DECIMAL_TAG);
        buf.writeInt(0);
        SliceCodec.writeCompact(buf, 1_000_000);
        buf.writeByte(1);

        assertRefused(buf, "BigDecimal unscaled length 1000000");
    }

    // --- Inside a slice-shaped record (the #4140 path) ---

    @Test
    void sliceRecordCarryingBothTypes_roundTrips_throughASliceRegistryOverTheFrameworkOne() {
        var slice = SliceCodec.sliceCodec(codec, List.of(quoteCodec()));
        var value = new Quote(Instant.parse("2026-04-20T10:00:00.5Z"), new BigDecimal("100.50"), 42L);
        Quote decoded = slice.decode(slice.encode(value));

        assertNotNull(decoded);
        assertEquals(value, decoded);
        assertEquals(2, decoded.minTotal().scale());
    }

    @Test
    void sliceRecordCarryingBothTypes_roundTrips_atTheExtremes() {
        var slice = SliceCodec.sliceCodec(codec, List.of(quoteCodec()));
        var value = new Quote(Instant.MIN, new BigDecimal(BigInteger.ONE.shiftLeft(4096).negate(), -7), Long.MIN_VALUE);
        Quote decoded = slice.decode(slice.encode(value));

        assertEquals(value, decoded);
    }
}
