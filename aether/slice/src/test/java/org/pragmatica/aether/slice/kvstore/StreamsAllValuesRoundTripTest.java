// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.SliceCodecsSliceApi;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CheckpointBlockId;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CursorValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.EntityCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupAssignment;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupKind;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamHolderValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamCodecsSlice;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// One round-trip table over every `@Codec` type nested in [Streams] (the real slice codec, not the harness's no-op serializer). The `@Codec`
/// processor does not walk a plain nested interface, so a type that loses its annotation is only caught by a round trip: removing `@Codec` from
/// [FenceTarget] turns its row (and the rows that carry it) red. The rows cover `Option` some and none and non-empty `Map`, `Set` and `List`
/// fields; [#everyNestedType_hasARow] pins that a type added to [Streams] without a row fails here.
class StreamsAllValuesRoundTripTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(SliceCodec.sliceCodec(SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                                                             SliceCodecsSliceApi.CODECS),
                                                                                       StreamCodecsSlice.CODECS),
                                                                  KvstoreCodecsSlice.CODECS);
    private static final StorageId A = StorageId.storageId("00000000-0000-0000-0000-000000000001").unwrap();
    private static final StorageId B = StorageId.storageId("00000000-0000-0000-0000-000000000002").unwrap();
    private static final OwnerEpoch E = OwnerEpoch.ownerEpoch(1, 2).unwrap();
    private static final NodeId NODE = NodeId.nodeId("core-3").unwrap();
    private static final StreamAddress ADDRESS = StreamAddress.streamAddress("orders:events:1.0.0").unwrap();

    private record Row(String name, Object value) {}

    private static RetentionPolicy retention(Option<Long> maxAgeMs, Option<Long> maxBytes, Option<Long> maxCount) {
        return RetentionPolicy.retentionPolicy(maxAgeMs, maxBytes, maxCount, true, RetentionCombinator.ALL);
    }

    private static PartitionMetaValue partitionMeta(Set<StorageId> isr, List<PartitionEpochStart> starts, Option<FenceTarget> pendingFence) {
        return PartitionMetaValue.partitionMetaValue(A, B, E, isr, Set.of(A, B), starts, pendingFence, 2, 7L);
    }

    private static Stream<Row> table() {
        var starts = List.of(PartitionEpochStart.partitionEpochStart(E, 9L));
        var assignments = Map.of(0, GroupAssignment.groupAssignment(NODE), 3, GroupAssignment.groupAssignment(NODE));
        var blockId = CheckpointBlockId.checkpointBlockId("ab".repeat(32)).unwrap();
        var declaration = StreamDeclaration.streamDeclaration(Option.none(), Option.none(), Option.none(), Option.some(1_024L));
        var someSettings = StreamSettings.streamSettings(65_536L, ConsistencyMode.STRONG, StreamCompression.LZ4, Option.some("orders-key"), Option.some(declaration));
        var someRetention = retention(Option.some(5L), Option.none(), Option.some(7L));

        return Stream.of(new Row("StreamNameIndexValue", StreamNameIndexValue.streamNameIndexValue(StreamUid.streamUid(11L, 22L))),
                         new Row("StreamLifecycleState", StreamLifecycleState.TOMBSTONED),
                         new Row("RetentionCombinator", RetentionCombinator.ALL),
                         new Row("RetentionPolicy some", someRetention),
                         new Row("RetentionPolicy none", retention(Option.none(), Option.none(), Option.none())),
                         new Row("StreamDefValue",
                                 StreamDefValue.streamDefValue(ADDRESS, 4, 3, 2, "streams", someRetention, StreamLifecycleState.ACTIVE, 17L, 7L, someSettings)),
                         new Row("StreamSettings some", someSettings),
                         new Row("StreamSettings none", StreamSettings.streamSettings(1_048_576L, ConsistencyMode.EVENTUAL, StreamCompression.NONE, Option.none(), Option.none())),
                         new Row("PartitionEpochStart", PartitionEpochStart.partitionEpochStart(E, 99L)),
                         new Row("FenceTarget", FenceTarget.fenceTarget(A)),
                         new Row("PartitionMetaValue fence some", partitionMeta(Set.of(A, B), starts, Option.some(FenceTarget.fenceTarget(B)))),
                         new Row("PartitionMetaValue fence none", partitionMeta(Set.of(A), starts, Option.none())),
                         new Row("LandingMarkValue", Streams.LandingMarkValue.landingMarkValue(5L << 32, 7L)),
                         new Row("DeclaredLossValue", Streams.DeclaredLossValue.declaredLossValue(9L, Set.of(A, B))),
                         new Row("DeclaredLossValue without ids", Streams.DeclaredLossValue.declaredLossValue(0L, Set.of())),
                         new Row("CursorValue", CursorValue.cursorValue(10L, E, 3L, 1_000L, 7L)),
                         new Row("GroupKind", GroupKind.READER),
                         new Row("GroupAssignment", GroupAssignment.groupAssignment(NODE)),
                         new Row("ConsumerGroupValue", ConsumerGroupValue.consumerGroupValue(4L, assignments, GroupKind.DECLARATIVE)),
                         new Row("CheckpointBlockId", blockId),
                         new Row("EntityCheckpointValue", EntityCheckpointValue.entityCheckpointValue(12L, E, blockId, 99L)),
                         new Row("StreamHolderValue", StreamHolderValue.streamHolderValue(5L, 6L, Option.some("boot-1"))));
    }

    private static Object roundTrip(Object original) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, original);

        return CODEC.read(buffer);
    }

    @Test
    void everyStreamsType_roundTripsThroughTheRealCodec() {
        var broken = table().filter(row -> !roundTripsToItself(row)).map(Row::name).toList();

        assertThat(broken).as("rows that do not decode to the value written").isEmpty();
    }

    private static boolean roundTripsToItself(Row row) {
        try {
            return row.value().equals(roundTrip(row.value()));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    @Test
    void everyNestedType_hasARow() {
        var covered = new HashSet<Class<?>>();

        table().forEach(row -> covered.add(row.value().getClass()));

        var declared = Stream.of(Streams.class.getDeclaredClasses()).filter(type -> type.isRecord() || type.isEnum()).toList();

        assertThat(covered).as("every record and enum nested in Streams has a round-trip row").containsAll(declared);
    }
}
