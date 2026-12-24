// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart.partitionEpochStart;
import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue.partitionMetaValue;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.PartitionEvent.AppendRequested.appendRequested;
import static org.pragmatica.aether.stream.engine.PartitionEvent.FenceProbed.fenceProbed;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LocalSyncDone.localSyncDone;
import static org.pragmatica.aether.stream.engine.PartitionEvent.LogDamaged.logDamaged;
import static org.pragmatica.aether.stream.engine.PartitionEvent.MetaCommitted.metaCommitted;
import static org.pragmatica.aether.stream.engine.PartitionEvent.RangeFetched.rangeFetched;
import static org.pragmatica.aether.stream.engine.PartitionEvent.ReplicateAppend.replicateAppend;
import static org.pragmatica.aether.stream.engine.PartitionEvent.StreamTombstoned.streamTombstoned;
import static org.pragmatica.aether.stream.engine.PartitionEvent.Ticked.ticked;
import static org.pragmatica.aether.stream.engine.PartitionState.Closed.closed;
import static org.pragmatica.aether.stream.engine.StepResult.stepResult;
import static org.pragmatica.aether.stream.storage.RawRecord.rawRecord;
import static org.pragmatica.aether.stream.storage.StoredRecord.storedRecord;
import static org.pragmatica.lang.Option.none;
import static org.assertj.core.api.Assertions.assertThat;


class ClosedStepTest {
    private static final StorageId SELF = StorageId.storageId("00000000-0000-7000-8000-000000000001").unwrap();
    private static final StorageId OWNER = StorageId.storageId("00000000-0000-7000-8000-000000000002").unwrap();
    private static final StreamUid UID = StreamUid.streamUid(1, 1);
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(1, 3).unwrap();
    private static final OwnerEpoch NEXT = OwnerEpoch.ownerEpoch(1, 4).unwrap();
    private static final PartitionState CLOSED = closed(UID, 7);
    private static final PartitionEngine ENGINE = PartitionEngine.partitionEngine(SELF, 0, 30_000L).unwrap();

    @Test
    void step_refusesAnAppend() {
        var request = appendRequested(42L, List.of(rawRecord(1, new byte[]{1})), 50_000L, 1_000L);

        assertThat(ENGINE.step(CLOSED, request)).isEqualTo(stepResult(CLOSED, List.of(refuseAppend(42L, AppendRefusal.CLOSED))));
    }

    @ParameterizedTest
    @MethodSource("otherEvents")
    void step_dropsEveryOtherEvent(PartitionEvent event) {
        assertThat(ENGINE.step(CLOSED, event)).isEqualTo(stepResult(CLOSED, List.of()));
    }

    static Stream<PartitionEvent> otherEvents() {
        var records = List.of(storedRecord(0, EPOCH, 1, new byte[]{1}));

        var meta = partitionMetaValue(SELF, SELF, NEXT, Set.of(SELF, OWNER), Set.of(SELF, OWNER), List.of(partitionEpochStart(NEXT, 0)), none(), 1, 20L);

        return Stream.of(metaCommitted(meta, 1_000L),
                         replicateAppend(UID, EPOCH, OWNER, -1, none(), records, -1, 1_000L),
                         rangeFetched(UID, EPOCH, OWNER, 0, records, -1, 1_000L),
                         localSyncDone(EPOCH, 0, 1_000L),
                         fenceProbed(UID, EPOCH, OWNER, 1_000L),
                         logDamaged(1_000L),
                         streamTombstoned(1_000L),
                         ticked(1_000L));
    }
}
