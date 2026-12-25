// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Random;
import java.util.function.Function;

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
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// Streams Wave 1 lane K, invariant 5: each `AetherKey.Streams` parser accepts exactly the image of its key's `asString`.
///
/// Enforcer: the parsers themselves (`StreamUid.streamUid(String)`, the canonical-number pattern, the strict escape pattern); the backup codec's re-encode
/// refusal is a backstop, not the enforcer. Failing inputs: an uppercase uid, the short uid `1-1-1-1-1`, a 35 or 37 character uid, an extra or a
/// missing segment, a negative, `+7` or zero-padded partition, an unknown or lowercase escape; a group id whose parts contain `/` or `%` must
/// round-trip and stay distinct, and a group or cursor key naming a blueprint version must be refused. A seeded property test runs `parse(asString(k)) == k`.
class StreamKeyTextTest {
    private static final StreamUid UID = StreamUid.streamUid(0x0123_4567_89ab_cdefL, 0x8765_4321_0fed_cba9L);
    private static final String UID_TEXT = "01234567-89ab-cdef-8765-43210fedcba9";
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final ConsumerGroupId GROUP = ConsumerGroupId.consumerGroupId("orders", "fold");

    private static void assertRefused(Function<String, ? extends Result<?>> parser, String text) {
        assertThat(parser.apply(text).isFailure()).as("refused: '" + text + "'").isTrue();
    }

    private static <K extends AetherKey> void assertRoundTrips(K key, Function<String, Result<K>> parser) {
        assertThat(parser.apply(key.asString()).unwrap()).as(key.asString()).isEqualTo(key);
    }

    @Test
    void everyKey_rendersUnderTheStreamsPrefix_withTheCanonicalUid() {
        assertThat(StreamDefKey.streamDefKey(UID).asString()).isEqualTo("streams/def/" + UID_TEXT);
        assertThat(PartitionMetaKey.partitionMetaKey(UID, 3).unwrap().asString()).isEqualTo("streams/partition-meta/" + UID_TEXT + "/3");
        assertThat(LandingMarkKey.landingMarkKey(UID, 3).unwrap().asString()).isEqualTo("streams/landing-mark/" + UID_TEXT + "/3");
        assertThat(DeclaredLossKey.declaredLossKey(UID, 3, OwnerEpoch.ownerEpoch(5L, 7L).unwrap()).unwrap().asString()).isEqualTo("streams/declared-loss/" + UID_TEXT + "/3/5/7");
        assertThat(EntityCheckpointKey.entityCheckpointKey(UID, 3).unwrap().asString()).isEqualTo("streams/entity-checkpoint/" + UID_TEXT + "/3");
        assertThat(ConsumerGroupKey.consumerGroupKey(UID, GROUP).asString()).isEqualTo("streams/group/" + UID_TEXT + "/orders/fold");
        assertThat(CursorKey.cursorKey(UID, GROUP, 3).unwrap().asString()).isEqualTo("streams/cursor/" + UID_TEXT + "/orders/fold/3");
        assertThat(StreamHolderKey.streamHolderKey(UID, NODE, ARTIFACT, 4L).unwrap().asString())
            .isEqualTo("streams/holder/" + UID_TEXT + "/core-7/org.example:orders:1.0.0/4");
        assertThat(StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("orders:events:1.0.0").unwrap()).asString())
            .isEqualTo("streams/name-index/orders:events:1.0.0");
    }

    @Test
    void nameIndexKey_roundTripsEveryKindOfAddress() {
        List.of("orders:events:1.0.0",
                "topic:orders:events:1.0.0",
                "orders:events:1.0.0.dlq",
                "topic:orders:events:1.0.0.dlq",
                "entity:orders",
                "entity:orders:events:1.0.0.dlq")
            .forEach(StreamKeyTextTest::assertNameIndexRoundTrip);
        assertRefused(StreamNameIndexKey::streamNameIndexKey, "streams/name-index/entity:orders/eu");
        assertRefused(StreamNameIndexKey::streamNameIndexKey, "streams/name-index/topic:events:1.0.0");
    }

    private static void assertNameIndexRoundTrip(String address) {
        var key = StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress(address).unwrap());

        assertThat(key.asString()).isEqualTo("streams/name-index/" + address);
        assertThat(StreamNameIndexKey.streamNameIndexKey(key.asString()).unwrap()).isEqualTo(key);
    }

    @Test
    void holder_refusesNonCanonicalArtifactText() {
        assertRefused(StreamHolderKey::streamHolderKey, "streams/holder/" + UID_TEXT + "/core-7/org.example:orders:01.0.0/0");
        assertRefused(StreamHolderKey::streamHolderKey, "streams/holder/" + UID_TEXT + "/core-7/org.example:orders:+1.0.0/0");
    }

    @Test
    void uid_refusals_areNamedPerKey() {
        var bad = List.of(UID_TEXT.toUpperCase(), "1-1-1-1-1", UID_TEXT.substring(1), UID_TEXT + "0", UID_TEXT.replace('-', '_'), "", UID_TEXT + " ");

        bad.forEach(uid -> assertRefused(StreamDefKey::streamDefKey, "streams/def/" + uid));
        bad.forEach(uid -> assertRefused(PartitionMetaKey::partitionMetaKey, "streams/partition-meta/" + uid + "/0"));
        bad.forEach(uid -> assertRefused(LandingMarkKey::landingMarkKey, "streams/landing-mark/" + uid + "/0"));
        bad.forEach(uid -> assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + uid + "/0/1/1"));
        bad.forEach(uid -> assertRefused(EntityCheckpointKey::entityCheckpointKey, "streams/entity-checkpoint/" + uid + "/0"));
        bad.forEach(uid -> assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + uid + "/orders/fold"));
        bad.forEach(uid -> assertRefused(CursorKey::cursorKey, "streams/cursor/" + uid + "/orders/fold/0"));
        bad.forEach(uid -> assertRefused(StreamHolderKey::streamHolderKey, "streams/holder/" + uid + "/core-7/org.example:orders:1.0.0/0"));
    }

    @Test
    void segmentCount_refusals() {
        assertRefused(StreamDefKey::streamDefKey, "streams/def/" + UID_TEXT + "/0");
        assertRefused(PartitionMetaKey::partitionMetaKey, "streams/partition-meta/" + UID_TEXT);
        assertRefused(LandingMarkKey::landingMarkKey, "streams/landing-mark/" + UID_TEXT);
        assertRefused(PartitionMetaKey::partitionMetaKey, "streams/partition-meta/" + UID_TEXT + "/1/2");
        assertRefused(LandingMarkKey::landingMarkKey, "streams/landing-mark/" + UID_TEXT + "/1/2");
        assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + UID_TEXT + "/1/2");
        assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + UID_TEXT + "/1/2/3/4");
        assertRefused(CursorKey::cursorKey, "streams/cursor/" + UID_TEXT + "/orders/fold");
        assertRefused(CursorKey::cursorKey, "streams/cursor/" + UID_TEXT + "/orders/fold/1/9");
        assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + UID_TEXT + "/orders");
        assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + UID_TEXT + "/orders/fold/x");
        assertRefused(StreamHolderKey::streamHolderKey, "streams/holder/" + UID_TEXT + "/core-7/org.example:orders:1.0.0");
    }

    @Test
    void number_refusals() {
        List.of("-1", "+7", "01", "00", "1.0", " 1", "", "2147483648", "x").forEach(number -> {
            assertRefused(PartitionMetaKey::partitionMetaKey, "streams/partition-meta/" + UID_TEXT + "/" + number);
            assertRefused(LandingMarkKey::landingMarkKey, "streams/landing-mark/" + UID_TEXT + "/" + number);
            assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + UID_TEXT + "/" + number + "/1/1");
            assertRefused(EntityCheckpointKey::entityCheckpointKey, "streams/entity-checkpoint/" + UID_TEXT + "/" + number);
            assertRefused(CursorKey::cursorKey, "streams/cursor/" + UID_TEXT + "/orders/fold/" + number);
        });
        List.of("0", "-1", "+4", "04", "", "9223372036854775808").forEach(part -> {
            assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + UID_TEXT + "/0/" + part + "/1");
            assertRefused(DeclaredLossKey::declaredLossKey, "streams/declared-loss/" + UID_TEXT + "/0/1/" + part);
        });
        List.of("-1", "+4", "04", "", "9223372036854775808").forEach(attempt -> assertRefused(StreamHolderKey::streamHolderKey,
                                                                                               "streams/holder/" + UID_TEXT + "/core-7/org.example:orders:1.0.0/" + attempt));
    }

    @Test
    void factories_refuseANegativePartitionOrAttempt() {
        assertThat(PartitionMetaKey.partitionMetaKey(UID, -1).isFailure()).isTrue();
        assertThat(LandingMarkKey.landingMarkKey(UID, -1).isFailure()).isTrue();
        assertThat(DeclaredLossKey.declaredLossKey(UID, -1, OwnerEpoch.ownerEpoch(1L, 1L).unwrap()).isFailure()).isTrue();
        assertThat(EntityCheckpointKey.entityCheckpointKey(UID, -1).isFailure()).isTrue();
        assertThat(CursorKey.cursorKey(UID, GROUP, -1).isFailure()).isTrue();
        assertThat(StreamHolderKey.streamHolderKey(UID, NODE, ARTIFACT, -1L).isFailure()).isTrue();
        assertThat(PartitionMetaKey.partitionMetaKey(UID, 0).isSuccess()).isTrue();
        assertThat(LandingMarkKey.landingMarkKey(UID, 0).isSuccess()).isTrue();
    }

    @Test
    void escapes_refusals() {
        List.of("%", "%4", "%41", "%2f", "a%", "%%", "%25%").forEach(part -> {
            assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + UID_TEXT + "/" + part + "/fold");
            assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + UID_TEXT + "/orders/" + part);
        });
        assertRefused(ConsumerGroupKey::consumerGroupKey, "streams/group/" + UID_TEXT + "/orders/fold/");
    }

    /// One consumer group and one cursor per partition across blueprint versions: the key text has no version segment, so a
    /// newer blueprint version has no second key to write. Built from text, because nothing in main sources builds a group
    /// id from a blueprint.
    @Test
    void groupAndCursorKeys_carryNoBlueprintVersion() {
        var group = "streams/group/" + UID_TEXT + "/orders/fold";
        var cursor = "streams/cursor/" + UID_TEXT + "/orders/fold/3";

        assertThat(ConsumerGroupKey.consumerGroupKey(group).map(ConsumerGroupKey::asString)).isEqualTo(Result.success(group));
        assertThat(CursorKey.cursorKey(cursor).map(CursorKey::asString)).isEqualTo(Result.success(cursor));
        assertRefused(ConsumerGroupKey::consumerGroupKey, group + "/v:1.0.0");
        assertRefused(CursorKey::cursorKey, "streams/cursor/" + UID_TEXT + "/orders/fold/v:1.0.0/3");
        assertRefused(ConsumerGroupKey::consumerGroupKey, group + "/-");
        assertRefused(CursorKey::cursorKey, "streams/cursor/" + UID_TEXT + "/orders/fold/-/3");
    }

    @Test
    void prefixes_doNotCrossAccept() {
        var def = StreamDefKey.streamDefKey(UID).asString();

        assertRefused(PartitionMetaKey::partitionMetaKey, def);
        assertRefused(LandingMarkKey::landingMarkKey, def);
        assertRefused(DeclaredLossKey::declaredLossKey, def);
        assertRefused(StreamDefKey::streamDefKey, "stream-cursor/orders/0/fold");
        assertRefused(StreamDefKey::streamDefKey, "consumer-group/" + UID_TEXT);
        assertRefused(StreamNameIndexKey::streamNameIndexKey, "streams/name-index/orders:events:01.0.0");
        assertRefused(StreamNameIndexKey::streamNameIndexKey, "streams/name-index/orders:events");
    }

    @Test
    void groupIds_withSlashAndPercent_roundTrip_andStayDistinct() {
        var groups = List.of(ConsumerGroupId.consumerGroupId("a/b", "c%d"),
                             ConsumerGroupId.consumerGroupId("a", "b/c%d"),
                             ConsumerGroupId.consumerGroupId("a/b", "v:%2F/"),
                             ConsumerGroupId.consumerGroupId("%2F", "%25"),
                             ConsumerGroupId.consumerGroupId("", ""),
                             ConsumerGroupId.consumerGroupId("line\nbreak", "ünï 日本 🚀"));

        groups.forEach(group -> assertRoundTrips(ConsumerGroupKey.consumerGroupKey(UID, group), ConsumerGroupKey::consumerGroupKey));
        groups.forEach(group -> assertRoundTrips(CursorKey.cursorKey(UID, group, 5).unwrap(), CursorKey::cursorKey));
        assertThat(groups.stream().map(group -> ConsumerGroupKey.consumerGroupKey(UID, group).asString()).distinct().count())
            .as("every group id has its own key text").isEqualTo(groups.size());
    }

    @Test
    void parseOfAsString_isTheIdentity_overSeededGeneratedKeys() {
        var random = new Random(4242L);
        var alphabet = "ab/%:-. \n_vé日";

        for (var index = 0; index < 2_000; index++) {
            var uid = StreamUid.streamUid(random.nextLong(), random.nextLong());
            var group = ConsumerGroupId.consumerGroupId(text(random, alphabet), text(random, alphabet));
            var partition = random.nextInt(Integer.MAX_VALUE);
            var attempt = random.nextLong() >>> 1;

            assertRoundTrips(StreamDefKey.streamDefKey(uid), StreamDefKey::streamDefKey);
            assertRoundTrips(PartitionMetaKey.partitionMetaKey(uid, partition).unwrap(), PartitionMetaKey::partitionMetaKey);
            assertRoundTrips(LandingMarkKey.landingMarkKey(uid, partition).unwrap(), LandingMarkKey::landingMarkKey);
            assertRoundTrips(DeclaredLossKey.declaredLossKey(uid, partition, OwnerEpoch.ownerEpoch(Math.max(1L, attempt), Math.max(1L, partition)).unwrap()).unwrap(), DeclaredLossKey::declaredLossKey);
            assertRoundTrips(EntityCheckpointKey.entityCheckpointKey(uid, partition).unwrap(), EntityCheckpointKey::entityCheckpointKey);
            assertRoundTrips(ConsumerGroupKey.consumerGroupKey(uid, group), ConsumerGroupKey::consumerGroupKey);
            assertRoundTrips(CursorKey.cursorKey(uid, group, partition).unwrap(), CursorKey::cursorKey);
            assertRoundTrips(StreamHolderKey.streamHolderKey(uid, NodeId.nodeId("n" + text(random, alphabet)).unwrap(), ARTIFACT, attempt).unwrap(),
                             StreamHolderKey::streamHolderKey);
        }
    }

    private static String text(Random random, String alphabet) {
        var length = random.nextInt(6);
        var builder = new StringBuilder();

        for (var position = 0; position < length; position++) {
            builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }

        return builder.toString();
    }
}
