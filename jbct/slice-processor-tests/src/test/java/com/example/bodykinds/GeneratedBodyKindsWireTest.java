// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.bodykinds;

import java.lang.reflect.Proxy;
import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.aether.slice.JsonCodecSettings;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.lang.Promise;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.TagMismatchException;
import org.pragmatica.serialization.UnknownEnumOrdinalException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Wire witnesses for #3920 (one binary body emitter), over EVERY field kind of the codec the slice's generated factory
/// registers for [Kinds].
///
/// The expected frame is built with the registry's own dispatch (`codec.write` of each boxed field), which is what the
/// slice factory wrote before the body statements moved into the shared emitter: an oracle that shares no text with the
/// emitter, so "the bytes written stay identical" is checked against the old layout, not against itself.
class GeneratedBodyKindsWireTest {
    private static final String KINDS = "com.example.bodykinds.Kinds";
    private static final Kinds SAMPLE = Kinds.kinds((byte) 1, (short) 2, 'c', 3, 4L, 5.5f, 6.5d, true, "text", Level.HIGH, Mood.CALM, 9);
    private static final List<String> INLINE_FIELDS = List.of("b", "s", "c", "i", "l", "f", "d", "z", "text");
    private static final int NOT_A_TAG = 99;
    private static final int LEVEL_FIELD = INLINE_FIELDS.size();
    private static final int MOOD_FIELD = LEVEL_FIELD + 1;
    private static SliceCodec codec;

    @BeforeAll
    static void buildTheGeneratedSliceCodec() {
        var slice = BodyKindsSliceFactory.bodyKindsSliceSlice(SliceCreationContext.sliceCreationContext(unused(SliceInvokerFacade.class),
                                                                                                         providingDefaultJsonSettings()))
                                         .await()
                                         .unwrap();

        codec = slice.codec(FrameworkCodecs.frameworkCodecs());
    }

    @Test
    void encode_everyKind_equalsTheRegistryDispatchFrame() {
        assertThat(codec.encode(SAMPLE)).isEqualTo(dispatchFrame(SAMPLE, allFields(SAMPLE).size()));
    }

    @Test
    void decode_everyKind_roundTrips() {
        assertThat((Kinds) codec.decode(codec.encode(SAMPLE))).isEqualTo(SAMPLE);
    }

    @Test
    void decode_falseBoolean_roundTrips() {
        var falseSample = Kinds.kinds((byte) 1, (short) 2, 'c', 3, 4L, 5.5f, 6.5d, false, "text", Level.LOW, Mood.UNKNOWN, 9);

        assertThat((Kinds) codec.decode(codec.encode(falseSample))).isEqualTo(falseSample);
    }

    /// Every inline field kind refuses a frame whose tag at its position is not the one its declared type writes; the
    /// refusal names the field. Before the shared emitter the slice-side reader dispatched on whatever tag arrived and
    /// cast, so this was a `ClassCastException` for the numeric kinds and silent garbage or a cast failure elsewhere.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8})
    void decode_fieldFramedWithAnotherTag_isRefusedAsTagMismatch(int field) {
        var corrupt = dispatchFrame(SAMPLE, field, NOT_A_TAG);

        assertThatThrownBy(() -> codec.decode(corrupt)).isInstanceOfSatisfying(TagMismatchException.class,
                                                                                refusal -> {
                                                                                    assertThat(refusal.subject()).isEqualTo(KINDS + "." + INLINE_FIELDS.get(field));
                                                                                    assertThat(refusal.actual()).isEqualTo(NOT_A_TAG);
                                                                                });
    }

    /// The witness shape of the ticket, on the neighbour that shares a width: an int framed as a long is a mismatch.
    @Test
    void decode_intFieldFramedAsLong_isRefusedAsTagMismatch() {
        var corrupt = dispatchFrame(SAMPLE, 3, SliceCodec.TAG_LONG);

        assertThatThrownBy(() -> codec.decode(corrupt)).isInstanceOfSatisfying(TagMismatchException.class,
                                                                                refusal -> assertThat(refusal.expected()).isEqualTo(SliceCodec.TAG_INT));
    }

    /// A boolean carries one of two tags; a frame with a numeric tag in its place is refused, not read as `false`.
    @Test
    void decode_booleanFieldFramedAsInt_isRefusedAsTagMismatch() {
        var corrupt = dispatchFrame(SAMPLE, 7, SliceCodec.TAG_INT);

        assertThatThrownBy(() -> codec.decode(corrupt)).isInstanceOf(TagMismatchException.class);
    }

    /// An enum that declares UNKNOWN last decodes an ordinal this node does not know to it, with the rest of the frame
    /// intact; one that does not fails with the typed exception naming the enum (#964).
    @Test
    void decode_unknownEnumOrdinal_followsTheEnumsDeclaredForm() {
        var decoded = (Kinds) codec.decode(withOrdinal(SAMPLE, MOOD_FIELD, Mood.class, 42));

        assertThat(decoded.mood()).isEqualTo(Mood.UNKNOWN);
        assertThat(decoded.boxed()).isEqualTo(9);
        assertThatThrownBy(() -> codec.decode(withOrdinal(SAMPLE, LEVEL_FIELD, Level.class, 42))).isInstanceOf(UnknownEnumOrdinalException.class);
    }

    /// The frame the registry's own dispatch writes for the first `fields` fields of `value`, in declaration order:
    /// the record's compact tag, then each field through `codec.write`.
    private static byte[] dispatchFrame(Kinds value, int fields) {
        var buf = startFrame();

        writeFields(buf, value, fields);

        return bytesOf(buf);
    }

    /// The same frame, cut before field `field` and continued with one raw byte where that field's tag belongs.
    private static byte[] dispatchFrame(Kinds value, int field, int rawTag) {
        var buf = startFrame();

        writeFields(buf, value, field);
        buf.writeByte(rawTag);
        buf.writeLong(0L);

        return bytesOf(buf);
    }

    /// The full frame with the ordinal of the enum field at `field` replaced by `ordinal`: the enum's own tag, which the
    /// registry derives from its fully-qualified name, then the raw ordinal.
    private static byte[] withOrdinal(Kinds value, int field, Class<? extends Enum<?>> type, int ordinal) {
        var buf = startFrame();

        writeFields(buf, value, field);
        SliceCodec.writeCompact(buf, SliceCodec.deterministicTag(type.getName()));
        SliceCodec.writeCompact(buf, ordinal);
        writeFieldsFrom(buf, value, field + 1);

        return bytesOf(buf);
    }

    private static ByteBuf startFrame() {
        var buf = Unpooled.buffer();

        SliceCodec.writeCompact(buf, SliceCodec.deterministicTag(KINDS));

        return buf;
    }

    private static void writeFields(ByteBuf buf, Kinds value, int fields) {
        var all = allFields(value);

        for (var i = 0; i < fields; i++) {
            codec.write(buf, all.get(i));
        }
    }

    private static void writeFieldsFrom(ByteBuf buf, Kinds value, int from) {
        var all = allFields(value);

        for (var i = from; i < all.size(); i++) {
            codec.write(buf, all.get(i));
        }
    }

    private static List<Object> allFields(Kinds value) {
        return List.of(value.b(), value.s(), value.c(), value.i(), value.l(), value.f(), value.d(), value.z(), value.text(),
                       value.level(), value.mood(), value.boxed());
    }

    private static byte[] bytesOf(ByteBuf buf) {
        var bytes = new byte[buf.readableBytes()];

        buf.readBytes(bytes);
        buf.release();

        return bytes;
    }

    // The factory provisions the implicit JSON settings for the route body; anything else is a test error.
    private static ResourceProviderFacade providingDefaultJsonSettings() {
        return (ResourceProviderFacade) Proxy.newProxyInstance(ResourceProviderFacade.class.getClassLoader(),
                                                               new Class[]{ResourceProviderFacade.class},
                                                               (_, method, args) -> {
                                                                   if (method.getName().equals("provide")
                                                                       && args[0] == JsonCodecSettings.class
                                                                       && "json".equals(args[1])) {
                                                                       return Promise.success(JsonCodecSettings.defaults());
                                                                   }

                                                                   throw new UnsupportedOperationException(method.getName());
                                                               });
    }

    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),
                                                new Class[]{type},
                                                (_, method, _) -> {
                                                    throw new UnsupportedOperationException(type.getSimpleName() + "."
                                                                                            + method.getName());
                                                }));
    }
}
