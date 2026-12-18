// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.GlobalDeleteLogValue;
import org.pragmatica.aether.slice.kvstore.DeleteLogEntry.DeleteEvent;
import org.pragmatica.aether.slice.kvstore.DeleteLogEntry.IncarnationClose;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// D-I2b, value side (DHT Wave 1 D2): every `GlobalDeleteLogValue` that exists, built by its factory or decoded from bytes,
/// holds one gap-free sequence. The first entry is NOT constrained to index 1 (a compacted log starts mid-sequence).
class GlobalDeleteLogValueTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);

    @Test
    void gapWithinAnIncarnation_isRefused() {
        assertRefused(event(1, 1), event(1, 3));
    }

    @Test
    void closeThatDoesNotMatchTheFollowingDelete_isRefused() {
        assertRefused(event(1, 1), close(1, 2, 2), event(1, 3));
    }

    @Test
    void firstDeleteOfTheNextIncarnation_mustBeIndexOne() {
        assertRefused(event(1, 1), close(1, 1, 2), event(2, 2));
        assertRefused(event(1, 1), close(1, 1, 2), event(2, 5));
    }

    @Test
    void repeatedDelete_isRefused() {
        assertRefused(event(1, 1), event(1, 1));
    }

    @Test
    void closeClaimingAnIndexNeverLogged_isRefused() {
        assertRefused(event(1, 1), close(1, 3, 2));
    }

    @Test
    void closeOfTheWrongIncarnation_isRefused() {
        assertRefused(event(1, 1), close(2, 1, 3));
    }

    @Test
    void closeWhoseNextIncarnationIsNotAbovePrevious_isRefused() {
        assertRefused(close(1, 1, 1));
        assertRefused(close(2, 1, 1));
        assertRefused(event(1, 1), close(1, 1, 1));
    }

    @Test
    void closeThatJumpsTheIncarnation_isRefused() {
        assertRefused(close(1, 0, 3));
        assertRefused(event(1, 1), close(1, 1, 5));
        assertRefused(close(Long.MAX_VALUE, 0, Long.MIN_VALUE));
    }

    @Test
    void closeThatJumpsAfterAnEarlierClose_isRefused() {
        assertRefused(close(1, 0, 2), close(2, 0, 4));
        assertRefused(event(1, 1), close(1, 1, 5), close(5, 0, 6));
    }

    @Test
    void closeAfterACloseThatNamesTheWrongIncarnation_isRefused() {
        assertRefused(close(1, 0, 2), close(3, 0, 4));
        assertRefused(close(1, 0, 2), close(1, 0, 2));
        assertRefused(close(1, 0, 2), close(2, 0, 2));
        assertRefused(close(2, 1, 3), close(1, 0, 2));
    }

    @Test
    void closeAfterAClosePretendingItRetainedDeletes_isRefused() {
        assertRefused(close(1, 0, 2), close(2, 3, 3));
        assertRefused(close(1, 0, 2), close(2, 1, 3));
    }

    @Test
    void closeAfterAClose_isTheSameTransitionAgain() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(close(1, 0, 2), close(2, 0, 3), close(3, 0, 4), event(4, 1)));

        assertThat(value.entries()).hasSize(4);
    }

    @Test
    void incarnationChangeWithNoClose_isRefused() {
        assertRefused(event(1, 1), event(2, 2));
        assertRefused(event(2, 1), event(1, 2));
    }

    @Test
    void indexesBelowTheirFloor_areRefused() {
        assertRefused(event(1, 0));
        assertRefused(event(1, -1));
        assertRefused(event(1, Long.MIN_VALUE));
        assertRefused(close(1, -1, 2));
        assertRefused(event(1, 0), event(1, 1));
    }

    @Test
    void indexThatWrapsAtTheTop_isRefused() {
        assertRefused(event(1, Long.MAX_VALUE), event(1, Long.MIN_VALUE));
    }

    @Test
    void indexesAtTheTop_areAccepted() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(event(1, Long.MAX_VALUE), close(1, Long.MAX_VALUE, 2), event(2, 1)));

        assertThat(value.entries()).hasSize(3);
    }

    @Test
    void deleteAfterACloseOfAnotherIncarnation_isRefused() {
        assertRefused(event(1, 1), close(1, 1, 2), event(3, 1));
    }

    @Test
    void aLogThatStartsMidSequence_isAccepted() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(event(1, 5), event(1, 6)));

        assertThat(value.entries()).containsExactly(event(1, 5), event(1, 6));
    }

    @Test
    void aLogThatIsOneCloseThenTheNextIncarnation_isAccepted() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(close(1, 0, 2), event(2, 1)));

        assertThat(value.entries()).hasSize(2);
    }

    @Test
    void theEmptyLog_isAccepted() {
        assertThat(GlobalDeleteLogValue.globalDeleteLogValue(0, List.of()).entries()).isEmpty();
    }

    @Test
    void aFullHistory_isAccepted() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(3, List.of(event(1, 1), event(1, 2), close(1, 2, 2),
                                                                         event(2, 1), close(2, 1, 3), close(3, 0, 4),
                                                                         event(4, 1), event(4, 2)));

        assertThat(value.entries()).hasSize(8);
    }

    @Test
    void decodedBytesWithAGap_areRefusedTheSameWay() {
        var good = encode(GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(event(1, 1), event(1, 2))));
        var next = encode(GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(event(1, 2), event(1, 3))));
        var gapped = withSecondIndexOf(good, next);

        assertThatThrownBy(() -> CODEC.<GlobalDeleteLogValue>read(Unpooled.wrappedBuffer(gapped))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theListIsImmutableAfterConstruction() {
        var source = new ArrayList<DeleteLogEntry>(List.of(event(1, 1), event(1, 2)));
        var value = GlobalDeleteLogValue.globalDeleteLogValue(0, source);

        source.add(event(1, 9));
        source.set(0, event(7, 7));

        assertThat(value.entries()).containsExactly(event(1, 1), event(1, 2));
        assertThatThrownBy(() -> value.entries().add(event(1, 3))).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void theBlockIdIsImmutableAfterConstructionAndAccess() {
        var source = block(7);
        var delete = DeleteEvent.deleteEvent(1, 1, source, GcStamp.gcStamp(5, 9));

        source[0] = 99;
        delete.blockId()[1] = 99;

        assertThat(delete.blockId()).isEqualTo(block(7));
        assertThat(delete).isEqualTo(event(1, 1));
        assertThat(delete.hashCode()).isEqualTo(event(1, 1).hashCode());
        assertThat(delete.toString()).isEqualTo(event(1, 1).toString());
    }

    private static void assertRefused(DeleteLogEntry... entries) {
        assertThatThrownBy(() -> GlobalDeleteLogValue.globalDeleteLogValue(0, List.of(entries))).isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] withSecondIndexOf(byte[] good, byte[] next) {
        var differing = new ArrayList<Integer>();

        for (var i = 0; i < good.length; i++) {
            if (good[i] != next[i]) {
                differing.add(i);
            }
        }

        assertThat(good).hasSameSizeAs(next);
        assertThat(differing).as("the two encodings differ in the two delIdx bytes only").hasSize(2);

        var gapped = good.clone();

        gapped[differing.get(1)] = next[differing.get(1)];

        return gapped;
    }

    private static byte[] encode(GlobalDeleteLogValue value) {
        ByteBuf buf = Unpooled.buffer();

        CODEC.write(buf, value);

        var bytes = new byte[buf.readableBytes()];

        buf.readBytes(bytes);

        return bytes;
    }

    private static DeleteEvent event(long authInc, long delIdx) {
        return DeleteEvent.deleteEvent(authInc, delIdx, block(7), GcStamp.gcStamp(5, 9));
    }

    private static IncarnationClose close(long prevInc, long lastRetainedIdx, long nextInc) {
        return IncarnationClose.incarnationClose(prevInc, lastRetainedIdx, nextInc);
    }

    private static byte[] block(int seed) {
        var bytes = new byte[32];

        for (var i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (seed + i);
        }

        return bytes;
    }
}
