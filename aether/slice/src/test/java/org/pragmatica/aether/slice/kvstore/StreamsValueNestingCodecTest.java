// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-STR-1 Q5: the `@Codec` processor generates codecs for records and enums nested two levels deep, `AetherValue.Streams.X`. The
/// value is an `AetherValue` variant declared inside a plain nested interface; the other two are helper types nested in the same interface.
class StreamsValueNestingCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);

    private static <T> T roundTrip(T original) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, original);

        return CODEC.read(buffer);
    }

    @Test
    void twoLevelNestedValue_roundTrips() {
        var value = StreamNameIndexValue.streamNameIndexValue(StreamUid.streamUid(11L, 22L));

        assertThat((Object) roundTrip(value)).isEqualTo(value);
    }

    @Test
    void twoLevelNestedHelperRecord_roundTrips() {
        var start = PartitionEpochStart.partitionEpochStart(OwnerEpoch.ownerEpoch(3, 4).unwrap(), 99L);

        assertThat((Object) roundTrip(start)).isEqualTo(start);
    }

    @Test
    void twoLevelNestedEnum_roundTrips() {
        assertThat((Object) roundTrip(StreamLifecycleState.TOMBSTONED)).isEqualTo(StreamLifecycleState.TOMBSTONED);
    }
}
