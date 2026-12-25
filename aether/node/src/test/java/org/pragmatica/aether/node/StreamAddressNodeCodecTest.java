// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant: a running node can decode every kind of stream address. The kinds are dispatched by tag, so each needs a codec in the registry the
/// node assembles; a registry a test puts together by hand does not show that.
class StreamAddressNodeCodecTest {
    private static final SliceCodec CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final List<String> EVERY_KIND = List.of("orders:events:1.0.0",
                                                           "topic:orders:events:1.0.0",
                                                           "orders:events:1.0.0.dlq",
                                                           "topic:orders:events:1.0.0.dlq",
                                                           "entity:orders:eu.dlq");

    @Test
    void nameIndexKey_ofEveryKind_roundTripsThroughTheNodeRegistry() {
        assertThat(EVERY_KIND).map(StreamAddressNodeCodecTest::address)
                              .map(StreamNameIndexKey::streamNameIndexKey)
                              .allSatisfy(StreamAddressNodeCodecTest::assertRoundTrip);
    }

    @Test
    void definition_ofEveryKind_roundTripsThroughTheNodeRegistry() {
        assertThat(EVERY_KIND).map(StreamAddressNodeCodecTest::address)
                              .map(StreamAddressNodeCodecTest::definition)
                              .allSatisfy(StreamAddressNodeCodecTest::assertRoundTrip);
    }

    private static StreamAddress address(String text) {
        return StreamAddress.streamAddress(text).unwrap();
    }

    private static StreamDefValue definition(StreamAddress address) {
        var retention = RetentionPolicy.retentionPolicy(Option.none(), Option.none(), Option.some(100L), false, RetentionCombinator.ANY);
        var declaration = StreamDeclaration.streamDeclaration(Option.none(), Option.none(), Option.none(), Option.some(1_024L));
        var settings = StreamSettings.streamSettings(65_536L, ConsistencyMode.STRONG, StreamCompression.LZ4, Option.some("orders-key"), Option.some(declaration));

        return StreamDefValue.streamDefValue(address, 4, 3, 2, "streams", retention, StreamLifecycleState.ACTIVE, 17L, 7L, settings);
    }

    private static void assertRoundTrip(Object value) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, value);

        assertThat((Object) CODEC.read(buffer)).isEqualTo(value);
    }
}
