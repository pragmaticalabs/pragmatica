// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalDeleteLogKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalGcSweepKey;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// DHT Wave 1 D3: the four Core KV keys hold their pinned wire tags (3260..3263, inside the dht-w1 reservation) and survive the codec unchanged.
/// Invariant: a tag, once released, names the same key forever. Enforcers: the `SystemTags` pins and the `wire-assignment-baseline.txt` TAG and SHAPE
/// lines. Failing input: a key re-pinned under another number, or a pin dropped, which this test names and the baseline tripwire flags.
class D3KeysCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);
    private static final String PREFIX = "org.pragmatica.aether.slice.kvstore.AetherKey.";

    @Test
    void keys_holdTheirPinnedTags() {
        assertThat(SystemTags.tagFor(PREFIX + "GlobalGcSweepKey")).isEqualTo(3260);
        assertThat(SystemTags.tagFor(PREFIX + "GlobalDeleteLogKey")).isEqualTo(3261);
        assertThat(SystemTags.tagFor(PREFIX + "EncryptionMarkerKey")).isEqualTo(3262);
        assertThat(SystemTags.tagFor(PREFIX + "ArtifactPointerKey")).isEqualTo(3263);
        assertThat(SystemTags.tagFor(PREFIX + "EncryptionMarkerCoveredKey")).as("O-1219-ENC-B").isEqualTo(3264);
    }

    @Test
    void coveredValue_holdsItsPinnedTag_andRoundTripsThroughTheCodec() {
        var value = EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue();

        assertThat(SystemTags.tagFor("org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue")).isEqualTo(3254);
        assertThat(roundTrip(value)).isEqualTo(value);
    }

    @Test
    void keys_roundTripThroughTheCodec() {
        var keys = List.<AetherKey>of(GlobalGcSweepKey.globalGcSweepKey(),
                                      GlobalDeleteLogKey.globalDeleteLogKey(1023).unwrap(),
                                      EncryptionMarkerKey.forNamespace("orders-ns").unwrap(),
                                      EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap(),
                                      ArtifactPointerKey.artifactPointerKey(ArtifactBase.artifactBase("org.example:orders-slice").unwrap(),
                                                                            "1.0.0",
                                                                            "slice.jar")
                                                        .unwrap());

        assertThat(keys).allSatisfy(key -> assertThat(roundTrip(key)).as(key.asString()).isEqualTo(key));
    }

    private static Object roundTrip(Object value) {
        var buf = Unpooled.buffer();

        CODEC.write(buf, value);

        return CODEC.read(buf);
    }
}
