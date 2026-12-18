// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/// The codec path of the streams identity value types: the generated `@Codec` registry (`StreamCodecsSlice.CODECS`) over
/// the framework codecs (`Option`, `String`), the same path the types take on the wire. Test-only helpers shared by the identity tests.
final class StreamIdentityCodecs {
    static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), StreamCodecsSlice.CODECS);

    private StreamIdentityCodecs() {}

    static <T> T roundTrip(T original) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, original);

        return CODEC.read(buffer);
    }

    /// The wire bytes of an `OwnerEpoch` carrying `(term, seq)` whatever they are: the header of a valid epoch, then the
    /// two tagged longs written raw, so a value the constructor refuses can still be put on the wire.
    static ByteBuf epochBytes(long term, long seq) {
        var valid = Unpooled.buffer();

        CODEC.write(valid, OwnerEpoch.ownerEpoch(1, 1).unwrap());

        var forged = Unpooled.buffer();
        var taggedLongs = 2 * (1 + Long.BYTES);

        forged.writeBytes(valid, valid.readableBytes() - taggedLongs);
        forged.writeByte(SliceCodec.TAG_LONG);
        forged.writeLong(term);
        forged.writeByte(SliceCodec.TAG_LONG);
        forged.writeLong(seq);

        return forged;
    }

    /// The wire bytes of a `CommandId` carrying `value` whatever it is: the header of a valid id, then the string raw.
    static ByteBuf commandBytes(String value) {
        var valid = Unpooled.buffer();
        var oneChar = Unpooled.buffer();

        CODEC.write(valid, CommandId.commandId("a").unwrap());
        SliceCodec.writeString(oneChar, "a");

        var forged = Unpooled.buffer();

        forged.writeBytes(valid, valid.readableBytes() - oneChar.readableBytes());
        SliceCodec.writeString(forged, value);

        return forged;
    }
}
