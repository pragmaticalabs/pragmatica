// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.ConsumerGroupKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.CursorKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamHolderKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamCodecsSlice;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Streams Wave 1 lane K: the `AetherKey.Streams` keys, nested one level inside a plain interface, hold their pinned wire tags (3192..3198 and 3216,
/// inside the streams-w1 reservation 3170..3239) and survive the codec unchanged (ruling C-STR-1 Q5: the codec processor reaches them through the sealed
/// root they implement). Invariant: a tag, once released, names the same key forever. Failing input: a key left unpinned or re-pinned.
class StreamKeysCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), StreamCodecsSlice.CODECS),
                                                                   KvstoreCodecsSlice.CODECS);
    private static final String PREFIX = "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.";

    @Test
    void keys_holdTheirPinnedTags() {
        assertThat(SystemTags.tagFor(PREFIX + "StreamNameIndexKey")).isEqualTo(3192);
        assertThat(SystemTags.tagFor(PREFIX + "StreamDefKey")).isEqualTo(3193);
        assertThat(SystemTags.tagFor(PREFIX + "PartitionMetaKey")).isEqualTo(3194);
        assertThat(SystemTags.tagFor(PREFIX + "CursorKey")).isEqualTo(3195);
        assertThat(SystemTags.tagFor(PREFIX + "ConsumerGroupKey")).isEqualTo(3196);
        assertThat(SystemTags.tagFor(PREFIX + "EntityCheckpointKey")).isEqualTo(3197);
        assertThat(SystemTags.tagFor(PREFIX + "StreamHolderKey")).isEqualTo(3198);
        assertThat(SystemTags.tagFor(PREFIX + "LandingMarkKey")).isEqualTo(3216);
        assertThat(SystemTags.tagFor(PREFIX + "DeclaredLossKey")).isEqualTo(3224);
    }

    @Test
    void keys_roundTripThroughTheCodec() {
        var uid = StreamUid.streamUid(11L, 22L);
        var group = ConsumerGroupId.consumerGroupId("orders/eu", "100%");
        var keys = List.<AetherKey>of(StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("orders:events:1.0.0").unwrap()),
                                      StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("topic:orders:events:1.0.0").unwrap()),
                                      StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("orders:events:1.0.0.dlq").unwrap()),
                                      StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("topic:orders:events:1.0.0.dlq").unwrap()),
                                      StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("entity:orders:eu.dlq").unwrap()),
                                      StreamDefKey.streamDefKey(uid),
                                      PartitionMetaKey.partitionMetaKey(uid, 3).unwrap(),
                                      LandingMarkKey.landingMarkKey(uid, 3).unwrap(),
                                      DeclaredLossKey.declaredLossKey(uid, 3, OwnerEpoch.ownerEpoch(5L << 32, 7L).unwrap()).unwrap(),
                                      CursorKey.cursorKey(uid, group, 3).unwrap(),
                                      ConsumerGroupKey.consumerGroupKey(uid, group),
                                      EntityCheckpointKey.entityCheckpointKey(uid, 3).unwrap(),
                                      StreamHolderKey.streamHolderKey(uid,
                                                                      NodeId.nodeId("core-3").unwrap(),
                                                                      Artifact.artifact("org.example:orders:1.0.0").unwrap(),
                                                                      2L)
                                                     .unwrap());

        assertThat(keys).allSatisfy(key -> assertThat(roundTrip(key)).as(key.asString()).isEqualTo(key));
    }

    private static Object roundTrip(Object value) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, value);

        return CODEC.read(buffer);
    }
}
