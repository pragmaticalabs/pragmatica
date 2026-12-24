// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GlobalDeleteLogValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GlobalGcSweepValue;
import org.pragmatica.aether.slice.kvstore.DeleteLogEntry.DeleteEvent;
import org.pragmatica.aether.slice.kvstore.DeleteLogEntry.IncarnationClose;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// DHT Wave 1 D2: every Core KV value the lane adds survives the codec unchanged, and the two that hold a block id compare by
/// content, because KV replay compares a stored value with the one it last delivered by `equals` (R-2).
class D2ValuesCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);

    @Test
    void gcSweepValue_roundTrips() {
        var value = GlobalGcSweepValue.globalGcSweepValue(GcStamp.gcStamp(3, 11));

        assertThat(roundTrip(value)).isEqualTo(value);
        assertThat(roundTrip(value)).isNotEqualTo(GlobalGcSweepValue.globalGcSweepValue(GcStamp.gcStamp(3, 12)));
    }

    @Test
    void deleteLogValue_roundTrips_everyEntryKind() {
        var value = GlobalDeleteLogValue.globalDeleteLogValue(17, List.of(event(1, 5), event(1, 6), IncarnationClose.incarnationClose(1, 6, 2), event(2, 1)));

        assertThat(roundTrip(value)).isEqualTo(value);
        assertThat(roundTrip(value).partition()).isEqualTo(17);
        assertThat(roundTrip(GlobalDeleteLogValue.globalDeleteLogValue(0, List.of()))).isEqualTo(GlobalDeleteLogValue.globalDeleteLogValue(0, List.of()));
    }

    @Test
    void encryptionMarker_roundTrips_bothValues_andStaysTiny() {
        assertThat(roundTrip(EncryptionMarkerValue.encryptionMarkerValue(true))).isEqualTo(EncryptionMarkerValue.encryptionMarkerValue(true));
        assertThat(roundTrip(EncryptionMarkerValue.encryptionMarkerValue(false))).isEqualTo(EncryptionMarkerValue.encryptionMarkerValue(false));
        assertThat(roundTrip(EncryptionMarkerValue.encryptionMarkerValue(true))).isNotEqualTo(EncryptionMarkerValue.encryptionMarkerValue(false));
        assertThat(encoded(EncryptionMarkerValue.encryptionMarkerValue(true)).readableBytes()).isLessThan(500);
    }

    @Test
    void artifactPointer_roundTrips_liveAndArchived_withValueEquality() {
        var live = ArtifactPointerValue.artifactPointerValue(block(3), Option.none());
        var archived = ArtifactPointerValue.artifactPointerValue(block(3), Option.some(1_700_000_000_000L));

        assertThat(roundTrip(live)).isEqualTo(live);
        assertThat(roundTrip(archived)).isEqualTo(archived);
        assertThat(roundTrip(archived).archivedAt()).isEqualTo(Option.some(1_700_000_000_000L));
        assertThat(roundTrip(live)).isNotEqualTo(archived);
        assertThat(roundTrip(live).hashCode()).isEqualTo(ArtifactPointerValue.artifactPointerValue(block(3), Option.none()).hashCode());
        assertThat(roundTrip(live)).isNotEqualTo(ArtifactPointerValue.artifactPointerValue(block(4), Option.none()));
    }

    @Test
    void artifactPointer_blockIdIsImmutableAfterConstructionAndAccess() {
        var source = block(3);
        var pointer = ArtifactPointerValue.artifactPointerValue(source, Option.none());

        source[0] = 99;
        pointer.manifestBlockId()[1] = 99;

        assertThat(pointer.manifestBlockId()).isEqualTo(block(3));
        assertThat(pointer).isEqualTo(ArtifactPointerValue.artifactPointerValue(block(3), Option.none()));
        assertThat(pointer.toString()).isEqualTo(ArtifactPointerValue.artifactPointerValue(block(3), Option.none()).toString());
    }

    private static <T> T roundTrip(T value) {
        return CODEC.read(encoded(value));
    }

    private static ByteBuf encoded(Object value) {
        var buf = Unpooled.buffer();

        CODEC.write(buf, value);

        return buf;
    }

    private static DeleteEvent event(long authInc, long delIdx) {
        return DeleteEvent.deleteEvent(authInc, delIdx, block(7), GcStamp.gcStamp(5, 9));
    }

    private static byte[] block(int seed) {
        var bytes = new byte[32];

        for (var i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (seed + i);
        }

        return bytes;
    }
}
