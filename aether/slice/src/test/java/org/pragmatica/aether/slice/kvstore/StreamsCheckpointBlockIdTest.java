// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.HexFormat;
import java.util.Random;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CheckpointBlockId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/// The checkpoint block id is a parsed value (ruling C-STR-V-1 F1): four longs, with one text entry, a `Result` factory that accepts exactly the
/// form `BlockId.hexString()` emits, `[0-9a-f]{64}`. `BlockId.fromHex` is not that form: it accepts any even length, uppercase and empty.
class StreamsCheckpointBlockIdTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);
    private static final String VALID = "0123456789abcdef".repeat(4);

    private record Refused(String name, String text) {}

    private static Stream<Refused> refusals() {
        return Stream.of(new Refused("empty", ""),
                         new Refused("63 chars", VALID.substring(1)),
                         new Refused("65 chars", VALID + "0"),
                         new Refused("62 valid chars", VALID.substring(2)),
                         new Refused("64 uppercase chars", VALID.toUpperCase()),
                         new Refused("64 chars, one uppercase", "A" + VALID.substring(1)),
                         new Refused("64 chars containing g", "g" + VALID.substring(1)),
                         new Refused("64 chars ending in a newline", VALID.substring(1) + "\n"),
                         new Refused("0x prefix on 62 digits", "0x" + VALID.substring(2)));
    }

    @TestFactory
    Stream<DynamicTest> malformedText_isRefused() {
        return refusals().map(refused -> dynamicTest(refused.name(),
                                                     () -> assertThat(CheckpointBlockId.checkpointBlockId(refused.text()).isFailure())
                                                         .as("%s must be refused", refused.name())
                                                         .isTrue()));
    }

    @Test
    void validText_isAcceptedAndPrintsUnchanged() {
        var parsed = CheckpointBlockId.checkpointBlockId(VALID).unwrap();

        assertThat(parsed.hex()).isEqualTo(VALID);
    }

    @Test
    void hex_survivesParseThenPrint_forRandomIds() {
        var random = new Random(4175L);
        var format = HexFormat.of();

        for (var round = 0; round < 1_000; round++) {
            var text = format.formatHex(randomBytes(random));

            assertThat(CheckpointBlockId.checkpointBlockId(text).unwrap().hex()).as("round %d", round).isEqualTo(text);
        }
    }

    @Test
    void anyFourLongs_printAsAccepted64LowercaseDigits() {
        var random = new Random(1883L);

        for (var round = 0; round < 1_000; round++) {
            var id = new CheckpointBlockId(random.nextLong(), random.nextLong(), random.nextLong(), random.nextLong());

            assertThat(CheckpointBlockId.checkpointBlockId(id.hex()).unwrap()).as("round %d", round).isEqualTo(id);
        }
    }

    /// A malformed decoded frame is unrepresentable: the codec rebuilds the record from four longs through the canonical constructor with no
    /// check (ruling #3019), and every four longs, the extremes included, is a well-formed SHA-256 id, so a decoded value prints as an id the
    /// text factory accepts.
    @Test
    void malformedDecodedFrame_isUnrepresentable() {
        var extremes = new long[] {0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE};

        for (var word : extremes) {
            var buffer = Unpooled.buffer();

            CODEC.write(buffer, new CheckpointBlockId(word, ~word, word, ~word));

            CheckpointBlockId decoded = CODEC.read(buffer);

            assertThat(CheckpointBlockId.checkpointBlockId(decoded.hex()).unwrap()).isEqualTo(decoded);
        }
    }

    private static byte[] randomBytes(Random random) {
        var bytes = new byte[32];

        random.nextBytes(bytes);

        return bytes;
    }
}
