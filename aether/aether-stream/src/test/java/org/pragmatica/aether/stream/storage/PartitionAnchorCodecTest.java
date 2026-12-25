// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.stream.Stream;

import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.aether.stream.storage.LogMark.Unrecognized;
import org.pragmatica.aether.stream.storage.PartitionAnchor.IndexOnly;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Restarting;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Settled;
import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexUnreadable;
import org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated;
import org.pragmatica.aether.stream.storage.PartitionStorageError.UnknownFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.resealed;
import static org.pragmatica.aether.stream.storage.IndexFixtures.encoded;
import static org.pragmatica.aether.stream.storage.IndexFixtures.unequal;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

class PartitionAnchorCodecTest {
    private static final byte FORMAT = 2;
    private static final byte SETTLED = 0;
    private static final byte RESTARTING = 1;

    private static final byte[] NO_MARK = {};
    private static final LogMark UNFINISHED = CatchUpUnfinished.catchUpUnfinished(epoch(9, 3));

    static Stream<PartitionAnchor> anchors() {
        return Stream.of(Settled.settled(AnchorBlockIndex.empty(), 0L, none()),
                         Settled.settled(AnchorBlockIndex.empty(), Long.MAX_VALUE, some(UNFINISHED)),
                         Settled.settled(unequal(), 7L, none()),
                         Settled.settled(unequal(), 7L, some(UNFINISHED)),
                         Settled.settled(unequal(), 7L, some(Unrecognized.unrecognized(new byte[]{2, 1, 5}))),
                         Restarting.restarting(AnchorBlockIndex.empty(), LogStart.logStart(0L, none()).unwrap(), UNFINISHED),
                         Restarting.restarting(unequal(), LogStart.logStart(10L, none()).unwrap(), UNFINISHED),
                         Restarting.restarting(unequal(), LogStart.logStart(10L, some(epoch(4, 2))).unwrap(), UNFINISHED));
    }

    /// Marks this build does not know: another version, another reason, no epoch, one that is none, a length of its own.
    static Stream<byte[]> unknownMarks() {
        return Stream.of(markImage(2, 1, 9L, 3L),
                         markImage(1, 2, 9L, 3L),
                         markImage(0, 0, 0L, 0L),
                         markImage(1, 1, 0L, 0L),
                         new byte[]{1},
                         new byte[]{1, 1},
                         Arrays.copyOf(markImage(1, 1, 9L, 3L), 19),
                         new byte[40_000]);
    }

    @ParameterizedTest
    @MethodSource("anchors")
    void decode_returnsWhatWasEncoded(PartitionAnchor anchor) {
        assertThat(PartitionAnchorCodec.decode(bytesOf(anchor)).unwrap()).isEqualTo(anchor);
    }

    @Test
    void encode_writesTheDocumentedFrame() {
        assertThat(bytesOf(Settled.settled(unequal(), 7L, none()))).isEqualTo(frame(FORMAT, SETTLED, 7L, 0L, 0L, NO_MARK));
        assertThat(bytesOf(Settled.settled(unequal(), 7L, some(UNFINISHED))))
            .isEqualTo(frame(FORMAT, SETTLED, 7L, 0L, 0L, markImage(1, 1, 9L, 3L)));
        assertThat(bytesOf(Restarting.restarting(unequal(), LogStart.logStart(10L, some(epoch(4, 2))).unwrap(), UNFINISHED)))
            .isEqualTo(frame(FORMAT, RESTARTING, 10L, 4L, 2L, markImage(1, 1, 9L, 3L)));
    }

    @ParameterizedTest
    @MethodSource("unknownMarks")
    void decode_anUnknownMark_isAMarkAndIsWrittenBackUnchanged(byte[] image) {
        var settled = frame(FORMAT, SETTLED, 7L, 0L, 0L, image);
        var restarting = frame(FORMAT, RESTARTING, 10L, 4L, 2L, image);
        var mark = Unrecognized.unrecognized(image);

        assertThat(PartitionAnchorCodec.decode(settled).unwrap()).isEqualTo(Settled.settled(unequal(), 7L, some(mark)));
        assertThat(bytesOf(PartitionAnchorCodec.decode(settled).unwrap())).isEqualTo(settled);
        assertThat(bytesOf(PartitionAnchorCodec.decode(restarting).unwrap())).isEqualTo(restarting);
    }

    @Test
    void decode_aMarkLongerThanTheFrame_isRefused() {
        var bytes = frame(FORMAT, SETTLED, 7L, 0L, 0L, NO_MARK);

        ByteBuffer.wrap(bytes).putShort(26, (short) 0xFFFF);

        assertThat(failureOf(PartitionAnchorCodec.decode(resealed(bytes)))).isInstanceOf(Truncated.class);
    }

    @Test
    void decode_readsAnIndexFrameAsTheFirstFormat() {
        assertThat(PartitionAnchorCodec.decode(encoded(unequal())).unwrap()).isEqualTo(IndexOnly.indexOnly(unequal()));
        assertThat(PartitionAnchorCodec.decode(encoded(AnchorBlockIndex.empty())).unwrap())
            .isEqualTo(IndexOnly.indexOnly(AnchorBlockIndex.empty()));
    }

    @ParameterizedTest
    @MethodSource("anchors")
    void decode_refusesEveryPrefix(PartitionAnchor anchor) {
        var bytes = bytesOf(anchor);

        for (var length = 0; length < bytes.length; length++) {
            assertThat(PartitionAnchorCodec.decode(Arrays.copyOf(bytes, length)).isFailure()).as("prefix of %d bytes", length).isTrue();
        }
    }

    @ParameterizedTest
    @MethodSource("anchors")
    void decode_refusesEveryChangedByte(PartitionAnchor anchor) {
        var bytes = bytesOf(anchor);

        for (var position = 0; position < bytes.length; position++) {
            for (var change = 1; change < 256; change++) {
                var changed = bytes.clone();

                changed[position] ^= (byte) change;
                assertThat(PartitionAnchorCodec.decode(changed).isFailure()).as("byte %d changed by %d", position, change).isTrue();
            }
        }
    }

    /// Frames with a valid checksum that the encoder never writes.
    @Test
    void decode_refusesForgedFrames() {
        assertThat(PartitionAnchorCodec.decode(frame(FORMAT, RESTARTING, 10L, 4L, 2L, markImage(1, 1, 9L, 3L))).isSuccess()).isTrue();

        assertThat(failureOf(PartitionAnchorCodec.decode(frame((byte) 3, SETTLED, 7L, 0L, 0L, NO_MARK)))).isInstanceOf(UnknownFormat.class);
        assertThat(failureOf(PartitionAnchorCodec.decode(frame(FORMAT, (byte) 2, 7L, 0L, 0L, NO_MARK)))).isInstanceOf(IndexUnreadable.class);
        assertThat(failureOf(PartitionAnchorCodec.decode(frame(FORMAT, SETTLED, 7L, 4L, 2L, NO_MARK)))).isInstanceOf(IndexUnreadable.class);
        assertThat(PartitionAnchorCodec.decode(frame(FORMAT, SETTLED, -1L, 0L, 0L, NO_MARK)).isFailure()).isTrue();
        assertThat(PartitionAnchorCodec.decode(frame(FORMAT, RESTARTING, -1L, 0L, 0L, markImage(1, 1, 9L, 3L))).isFailure()).isTrue();
        assertThat(PartitionAnchorCodec.decode(frame(FORMAT, RESTARTING, 0L, 4L, 2L, markImage(1, 1, 9L, 3L))).isFailure()).isTrue();
        assertThat(failureOf(PartitionAnchorCodec.decode(frame(FORMAT, RESTARTING, 10L, 4L, 2L, NO_MARK)))).isInstanceOf(IndexUnreadable.class);
    }

    private static byte[] bytesOf(PartitionAnchor anchor) {
        return PartitionAnchorCodec.encode(anchor).unwrap();
    }

    /// The documented frame around the index of [IndexFixtures#unequal], CRC32C trailer included, by an oracle independent of the codec.
    private static byte[] frame(byte format, byte kind, long lowOffset, long term, long seq, byte[] mark) {
        var index = IndexFixtures.rawFrame(unequal().entries());

        return resealed(ByteBuffer.allocate(28 + mark.length + index.length + 4)
                                  .put(format)
                                  .put(kind)
                                  .putLong(lowOffset)
                                  .putLong(term)
                                  .putLong(seq)
                                  .putShort((short) mark.length)
                                  .put(mark)
                                  .put(index)
                                  .array());
    }

    private static byte[] markImage(int version, int reason, long term, long seq) {
        return ByteBuffer.allocate(18)
                         .put((byte) version)
                         .put((byte) reason)
                         .putLong(term)
                         .putLong(seq)
                         .array();
    }
}
