// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The row StartAfterTotalLoss of [PartitionMetaTransitions]: the declared new beginning of a partition whose copies are lost. Every step goes through a
/// real `KVStore` leader transaction at the committed revision + 1. Each refusal breaks one condition of the row and is followed by the legal
/// step from the same committed value, so nothing else in the fixture can be the reason.
class StreamsStartAfterTotalLossTest {
    private static final StorageId A = id(1);
    private static final StorageId B = id(2);
    private static final StorageId C = id(3);
    /// Ids that were never replicas: disks that replaced the lost ones.
    private static final StorageId X = id(4);
    private static final StorageId Y = id(5);
    private static final StorageId Z = id(6);
    private static final Set<StorageId> ABC = Set.of(A, B, C);
    private static final Set<StorageId> XY = Set.of(X, Y);
    private static final Set<StorageId> XYZ = Set.of(X, Y, Z);
    private static final OwnerEpoch E1 = epoch(1, 1);
    private static final OwnerEpoch E2 = epoch(1, 2);
    private static final OwnerEpoch E3 = epoch(1, 3);
    private static final OwnerEpoch T2 = epoch(2, 1);
    private static final OwnerEpoch T2_NEXT = epoch(2, 2);
    private static final PartitionEpochStart AT_0 = start(E1, 0);
    private static final PartitionEpochStart AT_5 = start(E2, 5);
    private static final int CF = 2;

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

    private static PartitionMetaValue old(OwnerEpoch epoch, long revision, PartitionEpochStart... starts) {
        return PartitionMetaValue.partitionMetaValue(A, A, epoch, ABC, ABC, List.of(starts), Option.none(), CF, revision);
    }

    /// Epoch (1,2) with its start: committed starts 0 and 5.
    private PartitionMetaValue started() {
        assertThat(kv.step(Option.none(), old(E1, 1))).as("setup: first write").isTrue();
        assertThat(kv.step(Option.some(old(E1, 1)), old(E1, 2, AT_0))).as("setup: first start").isTrue();
        assertThat(kv.step(Option.some(old(E1, 2, AT_0)), old(E2, 3, AT_0))).as("setup: restart").isTrue();
        assertThat(kv.step(Option.some(old(E2, 3, AT_0)), old(E2, 4, AT_0, AT_5))).as("setup: second start").isTrue();

        return old(E2, 4, AT_0, AT_5);
    }

    /// Epoch (2,1), a term without any start: committed starts 0 and 5, both of term 1.
    private PartitionMetaValue unstartedTerm() {
        var from = started();

        assertThat(kv.step(Option.some(from), old(T2, 5, AT_0, AT_5))).as("setup: a later term").isTrue();

        return old(T2, 5, AT_0, AT_5);
    }

    private static PartitionMetaValue placed(PartitionMetaValue from,
                                             StorageId owner,
                                             StorageId activeOwner,
                                             OwnerEpoch epoch,
                                             Set<StorageId> isr,
                                             Set<StorageId> replicas,
                                             Option<StorageId> fence,
                                             int cf,
                                             PartitionEpochStart... starts) {
        return PartitionMetaValue.partitionMetaValue(owner,
                                                     activeOwner,
                                                     epoch,
                                                     isr,
                                                     replicas,
                                                     List.of(starts),
                                                     fence.map(FenceTarget::fenceTarget),
                                                     cf,
                                                     from.revision() + 1);
    }

    /// A legal placement on the new disks; only the lineage is the test's.
    private static PartitionMetaValue anew(PartitionMetaValue from, OwnerEpoch epoch, PartitionEpochStart... starts) {
        return placed(from, X, X, epoch, XY, XYZ, Option.none(), CF, starts);
    }

    private static PartitionMetaValue legal(PartitionMetaValue from) {
        return anew(from, T2_NEXT, AT_0, AT_5, start(T2_NEXT, 9));
    }

    private void assertAdmitted(PartitionMetaValue from, PartitionMetaValue to) {
        assertThat(kv.step(Option.some(from), to)).as("the step commits").isTrue();
        assertThat(kv.stored()).isEqualTo(to);
        assertThat(to.restoreRefusal()).as("a restore accepts what the row yields").isEqualTo(Option.none());
    }

    private void assertRefused(PartitionMetaValue from, PartitionMetaValue broken) {
        assertThat(kv.step(Option.some(from), broken)).as("the broken step").isFalse();
        assertThat(kv.sidePresent).as("a refused transaction applies none of its mutations").isFalse();
        assertThat(kv.stored()).as("the committed value is untouched").isEqualTo(from);
        assertAdmitted(from, legal(from));
    }

    @Test
    void startAboveTheLastOne_keepsEveryCommittedStart() {
        var from = started();

        assertAdmitted(from, anew(from, E3, AT_0, AT_5, start(E3, 9)));
    }

    @Test
    void startAtTheLastOne_keepsEveryCommittedStart() {
        var from = started();

        assertAdmitted(from, anew(from, E3, AT_0, AT_5, start(E3, 5)));
    }

    @Test
    void startBelowTheLastOne_removesTheStartsAboveIt() {
        var from = started();

        assertAdmitted(from, anew(from, E3, AT_0, start(E3, 3)));
    }

    @Test
    void startAtZero_keepsOnlyTheStartsAtZero() {
        var from = started();

        assertAdmitted(from, anew(from, E3, AT_0, start(E3, 0)));
    }

    @Test
    void start_isLegalInATermWithoutAStart() {
        var from = unstartedTerm();

        assertAdmitted(from, legal(from));
    }

    @Test
    void start_isLegalInALaterTermThanTheCommittedOne() {
        var from = started();

        assertAdmitted(from, anew(from, T2, AT_0, AT_5, start(T2, 9)));
    }

    /// A named surviving copy may stay, next to a replaced disk.
    @Test
    void committedReplica_mayStay() {
        var from = started();

        assertAdmitted(from, placed(from, C, C, E3, Set.of(C, X), Set.of(C, X, Y), Option.none(), CF, AT_0, AT_5, start(E3, 9)));
    }

    @Test
    void epochThatDoesNotRise_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2, AT_0, AT_5, start(T2, 9)));
    }

    @Test
    void changedCf_isRefused() {
        var from = unstartedTerm();

        assertThat(kv.step(Option.some(from), placed(from, X, X, T2_NEXT, XYZ, XYZ, Option.none(), CF + 1, AT_0, AT_5, start(T2_NEXT, 9)))).as("raised").isFalse();
        assertRefused(from, placed(from, X, X, T2_NEXT, XY, XYZ, Option.none(), CF - 1, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void activeOwnerOtherThanTheOwner_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, placed(from, X, Y, T2_NEXT, XY, XYZ, Option.none(), CF, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void ownerOutsideTheIsr_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, placed(from, Z, Z, T2_NEXT, XY, XYZ, Option.none(), CF, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void isrOutsideTheReplicas_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, placed(from, X, X, T2_NEXT, XY, Set.of(X, Z), Option.none(), CF, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void isrBelowTheCf_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, placed(from, X, X, T2_NEXT, Set.of(X), XYZ, Option.none(), CF, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void pendingFence_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, placed(from, X, X, T2_NEXT, XY, XYZ, Option.some(Y), CF, AT_0, AT_5, start(T2_NEXT, 9)));
    }

    @Test
    void noNewStart_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2_NEXT, AT_0, AT_5));
    }

    /// CommitFirstStartOfTerm may add the starts of older terms the winner's log has; here there is no winner.
    @Test
    void secondNewStart_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2_NEXT, AT_0, AT_5, start(E3, 7), start(T2_NEXT, 9)));
    }

    @Test
    void startOfAnotherEpoch_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2_NEXT, AT_0, AT_5, start(T2, 9)));
    }

    @Test
    void startBelowZero_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2_NEXT, start(T2_NEXT, -1)));
    }

    @Test
    void committedStartAboveTheNewOne_thatStays_isRefused() {
        var from = unstartedTerm();

        assertRefused(from, anew(from, T2_NEXT, AT_0, AT_5, start(T2_NEXT, 3)));
    }

    @Test
    void committedStartAtOrBelowTheNewOne_thatGoes_isRefused() {
        var from = unstartedTerm();

        assertThat(kv.step(Option.some(from), anew(from, T2_NEXT, AT_0, start(T2_NEXT, 5)))).as("the start at the same offset goes").isFalse();
        assertRefused(from, anew(from, T2_NEXT, start(T2_NEXT, 3)));
    }
}
