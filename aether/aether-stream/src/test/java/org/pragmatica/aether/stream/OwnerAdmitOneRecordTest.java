// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;

/// C-4110-1.am4 (#4110): [OwnerActivation#admit] judges activation on the SAME committed record whose epoch it returns. The
/// committed record is replaced between the gate's one read and its activation check: the gate reads the earlier record, while
/// every later read answers the record this node is activated for. The gate may refuse, or judge and carry one record; it never
/// judges the later record and carries the earlier record's epoch. Mutation M4: `isActivated` ignores the record passed in and
/// re-reads its own -> RED (it judges the activated later record and admits carrying the earlier epoch).
class OwnerAdmitOneRecordTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final NodeId SELF = new NodeId("self");
    private static final Epoch EARLIER_EPOCH = Epoch.epoch(0L, 1L, 0);
    private static final Epoch ACTIVATED_EPOCH = Epoch.epoch(0L, 2L, 0);

    private final AtomicBoolean earlierOnNextRead = new AtomicBoolean();
    private final OwnerActivation activation = OwnerActivation.ownerActivation(SELF,
                                                                               (_, _) -> nextCommittedRead(),
                                                                               (_, _) -> true,
                                                                               Option.some((_, _) -> Promise.success(Unit.unit())),
                                                                               () -> List.of(SELF),
                                                                               (_, _, _) -> Promise.success(-1L),
                                                                               (_, _) -> 0L,
                                                                               (_, _, _, _) -> Promise.success(0L),
                                                                               () -> true,
                                                                               (_, _, _, _, _) -> Promise.success(List.of()),
                                                                               _ -> Unit.unit(),
                                                                               PromotionTestRanges.NEVER_ALARM,
                                                                               OwnerActivation.RingIncarnation.NONE,
                                                                               OwnerActivation.LineageCommit.NONE,
                                                                               () -> true,
                                                                               _ -> 1);

    @Test
    void admit_recordReplacedAfterTheGatesRead_neverCarriesTheEpochOfARecordItDidNotJudge() {
        assertThat(activation.activate(STREAM, PARTITION).await().isSuccess()).isTrue();
        assertThat(activation.isActivated(STREAM, PARTITION)).as("activated for the later record").isTrue();

        earlierOnNextRead.set(true);
        var outcome = activation.admit(STREAM, PARTITION);

        assertThat(earlierOnNextRead).as("the gate's one committed read saw the earlier record").isFalse();
        outcome.onSuccess(epoch -> assertThat(epoch).as("an admission carries the epoch of the record it judged activated")
                                                    .isEqualTo(Option.some(ACTIVATED_EPOCH)));
    }

    /// The committed record: the earlier one exactly once after the test arms it, the activated one on every other read.
    private Option<StreamPartitionOwnershipValue> nextCommittedRead() {
        return Option.some(earlierOnNextRead.getAndSet(false)
                           ? ownedBySelf(EARLIER_EPOCH)
                           : ownedBySelf(ACTIVATED_EPOCH));
    }

    private static StreamPartitionOwnershipValue ownedBySelf(Epoch epoch) {
        return StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, epoch, 1L, HlcTimestamp.ZERO);
    }
}
