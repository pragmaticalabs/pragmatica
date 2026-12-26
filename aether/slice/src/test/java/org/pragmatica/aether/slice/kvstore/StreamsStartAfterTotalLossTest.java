// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.DeclaredLossValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A metadata step that raises the epoch and adds the start of that epoch at once is refused, with or without the record of a declared loss, because
/// the step is judged by the committed value and the new one only. Every step goes through a real `KVStore` leader transaction at the committed
/// revision + 1, and each refusal is followed by a legal step from the same committed value.
class StreamsStartAfterTotalLossTest {
    private static final StorageId A = id(1);
    private static final StorageId B = id(2);
    private static final StorageId C = id(3);
    /// Ids that were never replicas: disks that replaced the lost ones.
    private static final StorageId X = id(4);
    private static final StorageId Y = id(5);
    private static final StorageId Z = id(6);
    private static final Set<StorageId> ABC = Set.of(A, B, C);
    private static final OwnerEpoch E1 = epoch(1, 1);
    private static final OwnerEpoch E2 = epoch(1, 2);
    private static final OwnerEpoch E3 = epoch(1, 3);
    private static final OwnerEpoch T2 = epoch(2, 1);
    private static final PartitionEpochStart AT_0 = start(E1, 0);
    private static final PartitionEpochStart AT_5 = start(E2, 5);
    private static final long OFFSET = 9L;
    private static final int PARTITION = 3;
    private static final StreamUid UID = StreamUid.streamUid(11L, 22L);
    private static final StreamUid OTHER_UID = StreamUid.streamUid(11L, 23L);
    private static final DeclaredLossKey RECORD_KEY = recordKey(UID, PARTITION, E3);
    private static final DeclaredLossValue RECORD = DeclaredLossValue.declaredLossValue(OFFSET, ABC);

    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static StorageId id(int n) {
        return StorageId.storageId("00000000-0000-0000-0000-00000000000" + n).unwrap();
    }

    private static OwnerEpoch epoch(int term, int seq) {
        return OwnerEpoch.ownerEpoch(term, seq).unwrap();
    }

    private static PartitionEpochStart start(OwnerEpoch epoch, long offset) {
        return PartitionEpochStart.partitionEpochStart(epoch, offset);
    }

    private static DeclaredLossKey recordKey(StreamUid uid, int partition, OwnerEpoch epoch) {
        return DeclaredLossKey.declaredLossKey(uid, partition, epoch).unwrap();
    }

    private static PartitionMetaValue old(OwnerEpoch epoch, long revision, PartitionEpochStart... starts) {
        return PartitionMetaValue.partitionMetaValue(A, A, epoch, ABC, ABC, List.of(starts), Option.none(), 2, revision);
    }

    /// Epoch (1,2) with its start: committed starts 0 and 5.
    private PartitionMetaValue started() {
        assertThat(kv.step(Option.none(), old(E1, 1))).as("setup: first write").isTrue();
        assertThat(kv.step(Option.some(old(E1, 1)), old(E1, 2, AT_0))).as("setup: first start").isTrue();
        assertThat(kv.step(Option.some(old(E1, 2, AT_0)), old(E2, 3, AT_0))).as("setup: restart").isTrue();
        assertThat(kv.step(Option.some(old(E2, 3, AT_0)), old(E2, 4, AT_0, AT_5))).as("setup: second start").isTrue();

        return old(E2, 4, AT_0, AT_5);
    }

    /// The start of `epoch` on replaced disks: a full in-sync set, the owner active, no fence pending.
    private static PartitionMetaValue anew(PartitionMetaValue from, OwnerEpoch epoch, PartitionEpochStart... starts) {
        return PartitionMetaValue.partitionMetaValue(X,
                                                     X,
                                                     epoch,
                                                     Set.of(X, Y),
                                                     Set.of(X, Y, Z),
                                                     List.of(starts),
                                                     Option.none(),
                                                     2,
                                                     from.revision() + 1);
    }

    private static PartitionMetaValue startAtTheOffset(PartitionMetaValue from) {
        return anew(from, E3, AT_0, AT_5, start(E3, OFFSET));
    }

    private void assertUntouched(PartitionMetaValue from) {
        assertThat(kv.stored()).as("the committed value is untouched").isEqualTo(from);
    }

    /// The legal twin: the same owner restarts in the next epoch, without a start.
    private void assertStillSteps(PartitionMetaValue from) {
        assertThat(kv.step(Option.some(from), old(E3, from.revision() + 1, AT_0, AT_5))).as("the legal step").isTrue();
    }

    @Test
    void startWithoutARecord_isRefused() {
        var from = started();

        for (var broken : List.of(startAtTheOffset(from),
                                  anew(from, E3, AT_0, AT_5, start(E3, 5)),
                                  anew(from, E3, AT_0, start(E3, 3)),
                                  anew(from, E3, AT_0, start(E3, 0)),
                                  anew(from, T2, AT_0, AT_5, start(T2, OFFSET)))) {
            assertThat(kv.step(Option.some(from), broken)).as("%s", broken).isFalse();
            assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
            assertUntouched(from);
        }

        assertStillSteps(from);
    }

    @Test
    void startOnTheCommittedReplicas_isRefused() {
        var from = started();

        assertThat(kv.step(Option.some(from), old(E3, 5, AT_0, AT_5, start(E3, OFFSET)))).isFalse();
        assertUntouched(from);
        assertStillSteps(from);
    }

    @Test
    void recordAndStartInOneTransaction_areBothRefused() {
        var from = started();

        assertThat(kv.stepAfterRecord(RECORD_KEY, RECORD, Option.some(from), startAtTheOffset(from))).isFalse();
        assertThat(kv.stored(RECORD_KEY)).as("the record is not kept without the start").isEqualTo(Option.none());
        assertUntouched(from);
        assertThat(kv.stepAfterRecord(RECORD_KEY, RECORD, Option.some(from), old(E3, 5, AT_0, AT_5))).as("the same transaction with a legal step").isTrue();
        assertThat(kv.stored(RECORD_KEY)).isEqualTo(Option.some(RECORD));
    }

    @Test
    void startAfterACommittedRecord_isRefused_whateverTheRecordNames() {
        for (var key : List.of(RECORD_KEY, recordKey(UID, PARTITION, T2), recordKey(UID, PARTITION + 1, E3), recordKey(OTHER_UID, PARTITION, E3))) {
            assertRefusedAfter(key, RECORD);
        }

        assertRefusedAfter(RECORD_KEY, DeclaredLossValue.declaredLossValue(OFFSET + 1, ABC));
    }

    private void assertRefusedAfter(DeclaredLossKey key, DeclaredLossValue record) {
        kv = new StreamsKvHarness();
        var from = started();

        assertThat(kv.commit(key, record)).as("setup: the record of %s", key).isTrue();
        assertThat(kv.step(Option.some(from), startAtTheOffset(from))).as("the start after the record of %s", key).isFalse();
        assertUntouched(from);
        assertThat(kv.stored(key)).as("the committed record stays").isEqualTo(Option.some(record));
        assertStillSteps(from);
    }

    @Test
    void recordAlone_changesNoMetadata() {
        var from = started();

        assertThat(kv.commit(RECORD_KEY, RECORD)).isTrue();
        assertThat(kv.stored(RECORD_KEY)).isEqualTo(Option.some(RECORD));
        assertUntouched(from);
    }
}
