// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.block;
import static org.pragmatica.aether.stream.storage.BlockFixtures.encoded;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.resealed;

/// Property: a block frame decodes if and only if it is the encoder's image, `encode(decode(b)) == b`. The frames are
/// generated, then mutated with the CRC32C recomputed, so the checksum cannot be what refuses them. There is no runtime
/// re-encode check in [StreamBlockCodec] (ruling C-STR-P1-3): this test is where the property is held.
class StreamBlockCanonicalFrameTest {
    private static final int MUTATIONS_PER_SEED = 20_000;

    @Test
    void decode_acceptsEveryGeneratedFrame_andEncodesItBackToTheSameBytes() {
        for (var seed : seeds()) {
            var decoded = StreamBlockCodec.decode(seed);

            assertThat(decoded.isSuccess()).as("generated frame %s", describe(seed)).isTrue();
            assertThat(StreamBlockCodec.encode(decoded.unwrap()).unwrap()).isEqualTo(seed);
        }
    }

    @Test
    void decode_succeedsOnlyOnTheEncodersImage_forMutatedFramesWithTheCrcRecomputed() {
        var random = new Random(4171);
        var accepted = new ArrayList<String>();
        var runs = 0;

        for (var seed : seeds()) {
            for (var iteration = 0; iteration < MUTATIONS_PER_SEED; iteration++) {
                var mutated = resealed(mutate(seed, random));

                runs++;
                recordIfNonCanonicalAccept(mutated, accepted);
            }
            for (var cut = 4; cut < seed.length; cut++) {
                runs++;
                recordIfNonCanonicalAccept(resealed(Arrays.copyOf(seed, cut)), accepted);
            }
        }
        assertThat(runs).isGreaterThan(MUTATIONS_PER_SEED);
        assertThat(accepted).as("non-canonical block frames accepted").isEmpty();
    }

    /// The mini-index entry count sits 4 bytes before the entries; with one record it is at `length - 4 - 12 - 4`.
    @Test
    void decode_refusesACrcValidFrame_withANegativeOrOverstatedMiniIndexCount() {
        var seed = encoded(block(0, 1, 0, 64));
        var countAt = seed.length - 4 - 12 - 4;

        for (var count : new int[]{-1, Integer.MIN_VALUE, 2, 1_000_000, Integer.MAX_VALUE}) {
            var forged = seed.clone();

            ByteBuffer.wrap(forged).putInt(countAt, count);
            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).as("mini-index count %d", count).isNotNull();
        }
    }

    private static void recordIfNonCanonicalAccept(byte[] bytes, List<String> accepted) {
        var result = StreamBlockCodec.decode(bytes);

        if (result.isSuccess() && !Arrays.equals(StreamBlockCodec.encode(result.unwrap()).unwrap(), bytes)) {
            accepted.add(describe(bytes));
        }
    }

    private static List<byte[]> seeds() {
        return List.of(encoded(block(0, 1, 0, 64)),
                       encoded(block(5, 10, 3, 4)),
                       encoded(block(0, 3, 0, 1)),
                       encoded(block(100, 7, 20, 3)));
    }

    private static byte[] mutate(byte[] seed, Random random) {
        var bytes = seed.clone();
        var edits = 1 + random.nextInt(3);

        for (var edit = 0; edit < edits; edit++) {
            bytes[random.nextInt(bytes.length - 4)] = interesting(random);
        }

        return bytes;
    }

    private static byte interesting(Random random) {
        var edge = new byte[]{0, 1, -1, Byte.MIN_VALUE, Byte.MAX_VALUE};

        return random.nextBoolean() ? edge[random.nextInt(edge.length)] : (byte) random.nextInt();
    }

    private static String describe(byte[] bytes) {
        return HexFormat.of().formatHex(bytes, 0, Math.min(bytes.length, 96)) + " (" + bytes.length + " bytes)";
    }
}
