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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Option.None;
import org.pragmatica.lang.Option.Some;
import org.pragmatica.lang.Result.Failure;
import org.pragmatica.lang.Result.Success;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.vo.Currency;
import org.pragmatica.lang.vo.Money;
import org.pragmatica.serialization.SliceCodec.TagMapper;
import org.pragmatica.serialization.SliceCodec.TypeCodec;

import io.netty.buffer.ByteBuf;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.serialization.SliceCodec.*;


public sealed interface FrameworkCodecs {
    record unused() implements FrameworkCodecs {}

    TagMapper<Boolean> BOOLEAN_TAG_MAPPER = b -> b
                                                 ? TAG_TRUE
                                                 : TAG_FALSE;

    /// Every codec registered here is provided by the runtime: the slice processor reads this registry and generates
    /// nothing for these types.
    static SliceCodec frameworkCodecs() {
        return SliceCodec.sliceCodec(Stream.concat(wireCodecs().stream(),
                                                   JdkValueCodecs.jdkValueCodecs().stream())
                                           .toList());
    }

    private static List<TypeCodec<?>> wireCodecs() {
        return List.of(unitCodec(),
                       noneCodec(),
                       someCodec(),
                       successCodec(),
                       failureCodec(),
                       booleanTrueCodec(),
                       booleanFalseCodec(),
                       byteCodec(),
                       shortCodec(),
                       charCodec(),
                       intCodec(),
                       longCodec(),
                       floatCodec(),
                       doubleCodec(),
                       stringCodec(),
                       instantCodec(),
                       bigDecimalCodec(),
                       currencyCodec(),
                       moneyCodec(),
                       listCodec(),
                       setCodec(),
                       mapCodec(),
                       byteArrayCodec());
    }

    // --- Framework types ---
    private static TypeCodec<Unit> unitCodec() {
        return new TypeCodec<>(Unit.class,
                               TAG_UNIT,
                               (_, _, _) -> {},
                               (_, _) -> unit());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<None> noneCodec() {
        return new TypeCodec<>((Class) None.class,
                               TAG_NONE,
                               (_, _, _) -> {},
                               (_, _) -> Option.empty());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<Some> someCodec() {
        return new TypeCodec<>((Class) Some.class, TAG_SOME, FrameworkCodecs::writeSome, FrameworkCodecs::readSome);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<Success> successCodec() {
        return new TypeCodec<>((Class) Success.class,
                               TAG_SUCCESS,
                               FrameworkCodecs::writeSuccess,
                               FrameworkCodecs::readSuccess);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<Failure> failureCodec() {
        return new TypeCodec<>((Class) Failure.class,
                               TAG_FAILURE,
                               FrameworkCodecs::writeFailure,
                               FrameworkCodecs::readFailure);
    }

    private static TypeCodec<Boolean> booleanTrueCodec() {
        return new TypeCodec<>(Boolean.class,
                               TAG_TRUE,
                               BOOLEAN_TAG_MAPPER,
                               (_, _, _) -> {},
                               (_, _) -> Boolean.TRUE);
    }

    private static TypeCodec<Boolean> booleanFalseCodec() {
        return new TypeCodec<>(Boolean.class,
                               TAG_FALSE,
                               BOOLEAN_TAG_MAPPER,
                               (_, _, _) -> {},
                               (_, _) -> Boolean.FALSE);
    }

    // --- Numeric types ---
    private static TypeCodec<Byte> byteCodec() {
        return new TypeCodec<>(Byte.class, TAG_BYTE, (_, buf, val) -> buf.writeByte(val), (_, buf) -> buf.readByte());
    }

    private static TypeCodec<Short> shortCodec() {
        return new TypeCodec<>(Short.class, TAG_SHORT, (_, buf, val) -> buf.writeShort(val), (_, buf) -> buf.readShort());
    }

    private static TypeCodec<Character> charCodec() {
        return new TypeCodec<>(Character.class,
                               TAG_CHAR,
                               (_, buf, val) -> buf.writeChar(val),
                               (_, buf) -> buf.readChar());
    }

    private static TypeCodec<Integer> intCodec() {
        return new TypeCodec<>(Integer.class, TAG_INT, (_, buf, val) -> buf.writeInt(val), (_, buf) -> buf.readInt());
    }

    private static TypeCodec<Long> longCodec() {
        return new TypeCodec<>(Long.class, TAG_LONG, (_, buf, val) -> buf.writeLong(val), (_, buf) -> buf.readLong());
    }

    private static TypeCodec<Float> floatCodec() {
        return new TypeCodec<>(Float.class, TAG_FLOAT, (_, buf, val) -> buf.writeFloat(val), (_, buf) -> buf.readFloat());
    }

    private static TypeCodec<Double> doubleCodec() {
        return new TypeCodec<>(Double.class,
                               TAG_DOUBLE,
                               (_, buf, val) -> buf.writeDouble(val),
                               (_, buf) -> buf.readDouble());
    }

    // --- String ---
    private static TypeCodec<String> stringCodec() {
        return new TypeCodec<>(String.class,
                               TAG_STRING,
                               (_, buf, val) -> writeString(buf, val),
                               (_, buf) -> readString(buf));
    }

    // --- Value types ---
    /// `java.time.Instant`. Body layout, fixed 12 bytes, big-endian (Netty's default): `epochSecond` as a signed
    /// 8-byte long, then `nano` as a 4-byte int in `[0, 999_999_999]` (always non-negative, also for instants before
    /// the epoch: `Instant.ofEpochSecond(-1, 1)` is second -1, nano 1). The read refuses a nano outside that range
    /// instead of letting `Instant.ofEpochSecond` normalise it into a different instant. Tag [SliceCodec#TAG_INSTANT].
    private static TypeCodec<Instant> instantCodec() {
        return new TypeCodec<>(Instant.class,
                               TAG_INSTANT,
                               (_, buf, val) -> writeInstant(buf, val),
                               (_, buf) -> readInstant(buf));
    }

    /// `java.math.BigDecimal`. Body layout: `scale` as a signed 4-byte int (big-endian), then the unscaled value as a
    /// compact-length-prefixed ([SliceCodec#writeCompact]) byte string of `BigInteger.toByteArray()`: two's-complement,
    /// big-endian, minimal length, at least one byte (zero is `00`). The scale travels, so `1.0` and `1.00` stay
    /// distinct values (they are not `equals`) and a negative scale survives. The read refuses a length of zero or one
    /// larger than the bytes left in the frame, so a corrupt length cannot allocate more than the frame holds.
    /// Tag [SliceCodec#TAG_BIG_DECIMAL].
    private static TypeCodec<BigDecimal> bigDecimalCodec() {
        return new TypeCodec<>(BigDecimal.class,
                               TAG_BIG_DECIMAL,
                               (_, buf, val) -> writeBigDecimal(buf, val),
                               (_, buf) -> readBigDecimal(buf));
    }

    // Registered here and not generated: a generated codec reads through the constructor, and the slice processor
    // generates one for every type this registry lacks.
    private static TypeCodec<Currency> currencyCodec() {
        return new TypeCodec<>(Currency.class,
                               deterministicTag("org.pragmatica.lang.vo.Currency"),
                               (_, buf, val) -> writeString(buf, val.code()),
                               (_, buf) -> Currency.currency(readString(buf)).getOrThrow(IllegalArgumentException::new,
                                                                                         "Currency"));
    }

    // Read through the factory: the peer's JDK may give a currency other fraction digits, and an amount this node cannot
    // hold exactly must fail the read, not enter as a Money with a foreign scale.
    private static TypeCodec<Money> moneyCodec() {
        return new TypeCodec<>(Money.class,
                               deterministicTag("org.pragmatica.lang.vo.Money"),
                               (codec, buf, val) -> {
                                   codec.write(buf, val.amount());
                                   codec.write(buf, val.currency());
                               },
                               (codec, buf) -> Money.money(codec.<BigDecimal> read(buf), codec.<Currency> read(buf)).getOrThrow(IllegalArgumentException::new,
                                                                                                                                "Money"));
    }

    // --- Collections ---
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<List> listCodec() {
        return new TypeCodec<>((Class) List.class, TAG_ARRAY, FrameworkCodecs::writeList, FrameworkCodecs::readList);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<Set> setCodec() {
        return new TypeCodec<>((Class) Set.class, TAG_SET, FrameworkCodecs::writeSet, FrameworkCodecs::readSet);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TypeCodec<Map> mapCodec() {
        return new TypeCodec<>((Class) Map.class, TAG_MAP, FrameworkCodecs::writeMap, FrameworkCodecs::readMap);
    }

    private static TypeCodec<byte[]> byteArrayCodec() {
        return new TypeCodec<>(byte[].class,
                               TAG_BYTE_ARRAY,
                               FrameworkCodecs::writeByteArray,
                               FrameworkCodecs::readByteArray);
    }

    // --- Body writers/readers for container types ---
    @SuppressWarnings("rawtypes")
    private static void writeSome(SliceCodec codec, ByteBuf buf, Some value) {
        codec.write(buf, value.value());
    }

    @SuppressWarnings("rawtypes")
    private static Some readSome(SliceCodec codec, ByteBuf buf) {
        return new Some(codec.read(buf));
    }

    @SuppressWarnings("rawtypes")
    private static void writeSuccess(SliceCodec codec, ByteBuf buf, Success value) {
        codec.write(buf, value.value());
    }

    @SuppressWarnings("rawtypes")
    private static Success readSuccess(SliceCodec codec, ByteBuf buf) {
        return new Success(codec.read(buf));
    }

    @SuppressWarnings("rawtypes")
    private static void writeFailure(SliceCodec codec, ByteBuf buf, Failure value) {
        codec.write(buf, value.cause());
    }

    @SuppressWarnings({"rawtypes"})
    private static Failure readFailure(SliceCodec codec, ByteBuf buf) {
        return new Failure(codec.read(buf));
    }

    // --- Value type writers/readers ---
    private static void writeInstant(ByteBuf buf, Instant value) {
        buf.writeLong(value.getEpochSecond());
        buf.writeInt(value.getNano());
    }

    private static Instant readInstant(ByteBuf buf) {
        var epochSecond = buf.readLong();
        var nano = buf.readInt();

        if (nano < 0 || nano > 999_999_999) {
            throw new IllegalArgumentException("Instant nano " + nano + " is outside [0, 999999999]");
        }

        return Instant.ofEpochSecond(epochSecond, nano);
    }

    private static void writeBigDecimal(ByteBuf buf, BigDecimal value) {
        var unscaled = value.unscaledValue().toByteArray();

        buf.writeInt(value.scale());
        writeCompact(buf, unscaled.length);
        buf.writeBytes(unscaled);
    }

    private static BigDecimal readBigDecimal(ByteBuf buf) {
        var scale = buf.readInt();
        var length = readLength(buf, 1, "BigDecimal unscaled length");
        var unscaled = new byte[length];

        buf.readBytes(unscaled);

        return new BigDecimal(new BigInteger(unscaled), scale);
    }

    // --- Collection writers/readers ---
    @SuppressWarnings("rawtypes")
    private static void writeList(SliceCodec codec, ByteBuf buf, List value) {
        writeCompact(buf, value.size());
        for (var elem : value) {
            codec.write(buf, elem);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static List readList(SliceCodec codec, ByteBuf buf) {
        var len = readLength(buf, 0, "List count");
        var list = new ArrayList(len);

        for (int i = 0; i < len; i++) {
            list.add(codec.read(buf));
        }

        return List.copyOf(list);
    }

    @SuppressWarnings("rawtypes")
    private static void writeSet(SliceCodec codec, ByteBuf buf, Set value) {
        if (codec.canonicalCollections()) {
            var encoded = ((Set<?>) value).stream()
                                          .map(codec::encode)
                                          .sorted(java.util.Arrays::compareUnsigned)
                                          .toList();

            writeCompact(buf, encoded.size());
            encoded.forEach(buf::writeBytes);

            return;
        }

        writeCompact(buf, value.size());
        for (var elem : value) {
            codec.write(buf, elem);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Set readSet(SliceCodec codec, ByteBuf buf) {
        var len = readLength(buf, 0, "Set count");
        var set = new LinkedHashSet(len);

        for (int i = 0; i < len; i++) {
            set.add(codec.read(buf));
        }

        refuseCollapsed("Set", "elements", len, set.size());

        return Set.copyOf(set);
    }

    @SuppressWarnings("rawtypes")
    private static void writeMap(SliceCodec codec, ByteBuf buf, Map value) {
        if (codec.canonicalCollections()) {
            writeCanonicalMap(codec, buf, value);

            return;
        }

        writeCompact(buf, value.size());
        for (var entry : ((Map<?, ?>) value).entrySet()) {
            codec.write(buf, entry.getKey());
            codec.write(buf, entry.getValue());
        }
    }

    record CanonicalEntry(byte[] key, Object value) {}

    private static void writeCanonicalMap(SliceCodec codec, ByteBuf buffer, Map<?, ?> value) {
        var entries = value.entrySet()
                           .stream()
                           .map(entry -> new CanonicalEntry(codec.encode(entry.getKey()),
                                                            entry.getValue()))
                           .sorted((left, right) -> java.util.Arrays.compareUnsigned(left.key(),
                                                                                     right.key()))
                           .toList();

        writeCompact(buffer, entries.size());
        for (var entry : entries) {
            buffer.writeBytes(entry.key());
            codec.write(buffer, entry.value());
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Map readMap(SliceCodec codec, ByteBuf buf) {
        var len = readEntryCount(buf);
        var map = new LinkedHashMap(len);

        for (int i = 0; i < len; i++) {
            var key = codec.read(buf);
            var val = codec.read(buf);

            map.put(key, val);
        }

        refuseCollapsed("Map", "keys", len, map.size());

        return Map.copyOf(map);
    }

    /// A map entry is a key and a value, so it takes at least two bytes.
    private static int readEntryCount(ByteBuf buf) {
        var count = readLength(buf, 0, "Map count");

        if (count > buf.readableBytes() / 2) {
            throw new IllegalArgumentException("Map count " + count
                                              + " is more than half of the " + buf.readableBytes()
                                              + " bytes left in the frame");
        }

        return count;
    }

    /// Values distinct where they are sent can be equal where they arrive (a `String` keeps no unpaired surrogate), and a
    /// set or map would then hold fewer than were sent. The refusal names counts, never a value.
    private static void refuseCollapsed(String type, String unit, int announced, int arrived) {
        if (arrived < announced) {
            throw new IllegalArgumentException(type
                                              + " announced " + announced
                                              + " " + unit
                                              + ", " + arrived
                                              + " distinct arrived");
        }
    }

    private static void writeByteArray(SliceCodec codec, ByteBuf buf, byte[] value) {
        writeCompact(buf, value.length);
        buf.writeBytes(value);
    }

    private static byte[] readByteArray(SliceCodec codec, ByteBuf buf) {
        var len = readLength(buf, 0, "Byte array length");
        var bytes = new byte[len];

        buf.readBytes(bytes);

        return bytes;
    }
}
