// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainOutcome;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodePlacement;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1 lane L1: the node record value and every part of it cross consensus, so each needs its assigned tag
/// (3130..3144; `RingId` and `CommunityId` moved to dht-api and are re-pinned at 3240..3242, C-SEAM-2) and a lossless binary
/// round trip through the node codec. Nothing writes a [NodeRecordValue] yet; this pins
/// the wire form before something does.
class NodeRecordCodecTest {
    private static final String KV = "org.pragmatica.aether.slice.kvstore.";
    private static final String DHT = "org.pragmatica.dht.api.";
    private static final NodeId NODE = NodeId.nodeId("member-7").unwrap();
    private static final NodeId REPLACEMENT = NodeId.nodeId("member-8").unwrap();

    private static final String STORAGE_UUID = "3f2b8c1e-5a4d-4e7f-9b0a-1c2d3e4f5a6b";

    private static final List<Object> EVERY_PART = List.of(BootToken.bootToken(0L),
                                                           BootToken.bootToken(Long.MIN_VALUE),
                                                           BootToken.bootToken(Long.MAX_VALUE),
                                                           CommunityId.communityId("community-1"),
                                                           StorageId.storageId(STORAGE_UUID).unwrap(),
                                                           NodePlacement.nodePlacement("hetzner-eu", Option.some("fsn1"), "i-42"),
                                                           NodePlacement.nodePlacement("bootstrap", Option.none(), ""),
                                                           RingId.Global.global(),
                                                           RingId.Community.community(CommunityId.communityId("community-1")),
                                                           DrainSpec.drainSpec(RingId.Global.global(), 3L, 1_760_000_000_123L, DrainCause.COMMANDED),
                                                           DrainSpec.drainSpec(RingId.Community.community(CommunityId.communityId("c-9")),
                                                                               Long.MAX_VALUE,
                                                                               0L,
                                                                               DrainCause.MOVEMENT),
                                                           DrainOutcome.NoneNeverJoined.noneNeverJoined(),
                                                           DrainOutcome.NoneUnplannedFailure.noneUnplannedFailure(),
                                                           DrainOutcome.SafeHalt.safeHalt(),
                                                           DrainOutcome.AtRisk.atRisk("last copy not confirmed"));

    @Test
    void everyType_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(KV + "BootToken")).isEqualTo(3130);
        assertThat(SystemTags.tagFor(DHT + "CommunityId")).isEqualTo(3242);
        assertThat(SystemTags.tagFor(KV + "StorageId")).isEqualTo(3132);
        assertThat(SystemTags.tagFor(KV + "NodePlacement")).isEqualTo(3133);
        assertThat(SystemTags.tagFor(KV + "NodeRecordRole")).isEqualTo(3134);
        assertThat(SystemTags.tagFor(KV + "NodePhase")).isEqualTo(3135);
        assertThat(SystemTags.tagFor(KV + "DrainCause")).isEqualTo(3136);
        assertThat(SystemTags.tagFor(DHT + "RingId.Global")).isEqualTo(3240);
        assertThat(SystemTags.tagFor(DHT + "RingId.Community")).isEqualTo(3241);
        assertThat(SystemTags.tagFor(KV + "DrainSpec")).isEqualTo(3139);
        assertThat(SystemTags.tagFor(KV + "DrainOutcome.NoneNeverJoined")).isEqualTo(3140);
        assertThat(SystemTags.tagFor(KV + "DrainOutcome.NoneUnplannedFailure")).isEqualTo(3141);
        assertThat(SystemTags.tagFor(KV + "DrainOutcome.SafeHalt")).isEqualTo(3142);
        assertThat(SystemTags.tagFor(KV + "DrainOutcome.AtRisk")).isEqualTo(3143);
        assertThat(SystemTags.tagFor(KV + "AetherValue.NodeRecordValue")).isEqualTo(3144);
    }

    @Test
    void everyType_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName).containsEntry(KV + "BootToken", 3130)
                              .containsEntry(DHT + "CommunityId", 3242)
                              .containsEntry(KV + "StorageId", 3132)
                              .containsEntry(KV + "NodePlacement", 3133)
                              .containsEntry(KV + "NodeRecordRole", 3134)
                              .containsEntry(KV + "NodePhase", 3135)
                              .containsEntry(KV + "DrainCause", 3136)
                              .containsEntry(DHT + "RingId.Global", 3240)
                              .containsEntry(DHT + "RingId.Community", 3241)
                              .containsEntry(KV + "DrainSpec", 3139)
                              .containsEntry(KV + "DrainOutcome.NoneNeverJoined", 3140)
                              .containsEntry(KV + "DrainOutcome.NoneUnplannedFailure", 3141)
                              .containsEntry(KV + "DrainOutcome.SafeHalt", 3142)
                              .containsEntry(KV + "DrainOutcome.AtRisk", 3143)
                              .containsEntry(KV + "AetherValue.NodeRecordValue", 3144);
    }

    @Test
    void everyPart_roundTripsLosslessly() {
        EVERY_PART.forEach(NodeRecordCodecTest::roundTrip);
    }

    @Test
    void everyPhase_roundTrips() {
        Stream.of(NodePhase.values())
              .forEach(NodeRecordCodecTest::roundTrip);
    }

    @Test
    void everyRole_roundTrips() {
        Stream.of(NodeRecordRole.values())
              .forEach(NodeRecordCodecTest::roundTrip);
    }

    @Test
    void everyDrainCause_roundTrips() {
        Stream.of(DrainCause.values())
              .forEach(NodeRecordCodecTest::roundTrip);
    }

    @Test
    void record_withEveryOptionalAbsent_roundTrips() {
        roundTrip(record(1L, NodePhase.RESERVED, NodeRecordRole.CORE));
    }

    @Test
    void record_withEveryOptionalPresent_roundTrips() {
        roundTrip(NodeRecordValue.nodeRecordValue(Long.MAX_VALUE,
                                                  NodePhase.DRAINING,
                                                  NodeRecordRole.WORKER,
                                                  Option.some(CommunityId.communityId("community-1")),
                                                  Option.some(StorageId.storageId(STORAGE_UUID).unwrap()),
                                                  Option.some(NodePlacement.nodePlacement("hetzner-eu", Option.some("fsn1"), "i-42")),
                                                  Option.some(BootToken.bootToken(-5L)),
                                                  Option.some(DrainSpec.drainSpec(RingId.Community.community(CommunityId.communityId("community-1")),
                                                                                  4L,
                                                                                  1_760_000_000_123L,
                                                                                  DrainCause.REPLACE)),
                                                  Option.some(DrainOutcome.AtRisk.atRisk("last copy not confirmed")),
                                                  Option.some(REPLACEMENT),
                                                  1_760_000_000_000L,
                                                  Integer.MAX_VALUE,
                                                  Option.some(Long.MIN_VALUE)));
    }

    @Test
    void record_roundTripsUnderEveryPhaseAndEveryDrainOutcome() {
        for (var phase : NodePhase.values()) {
            roundTrip(record(2L, phase, NodeRecordRole.CORE));
        }

        for (var outcome : List.of(DrainOutcome.NoneNeverJoined.noneNeverJoined(),
                                   DrainOutcome.NoneUnplannedFailure.noneUnplannedFailure(),
                                   DrainOutcome.SafeHalt.safeHalt(),
                                   DrainOutcome.AtRisk.atRisk("r"))) {
            roundTrip(withOutcome(outcome));
        }
    }

    @Test
    void record_isAnAetherValue_andReadsBackAsOne() {
        AetherValue value = record(1L, NodePhase.ACTIVE, NodeRecordRole.CORE);
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var buffer = Unpooled.buffer();

        codec.write(buffer, value);
        AetherValue decoded = codec.read(buffer);

        assertThat(decoded).isEqualTo(value);
    }

    private static NodeRecordValue record(long recordEpoch, NodePhase phase, NodeRecordRole role) {
        return NodeRecordValue.nodeRecordValue(recordEpoch,
                                               phase,
                                               role,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    private static NodeRecordValue withOutcome(DrainOutcome outcome) {
        return NodeRecordValue.nodeRecordValue(5L,
                                               NodePhase.DEPARTED,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(1L)),
                                               Option.none(),
                                               Option.some(outcome),
                                               Option.some(NODE),
                                               0L,
                                               0,
                                               Option.none());
    }

    private static void roundTrip(Object value) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, value);
        var encoded = ByteBufUtil.getBytes(first);
        Object decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);

        assertThat(decoded).isEqualTo(value);
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }
}
