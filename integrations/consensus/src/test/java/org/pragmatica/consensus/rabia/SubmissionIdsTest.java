// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import org.junit.jupiter.api.Test;
import org.pragmatica.utility.ULID;

import java.util.HashSet;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The mint floor of #4334: after a stamp S reached the node, every id it mints is above S, and never S plus one.
class SubmissionIdsTest {
    private static final long BEHIND = 1_000L;
    private static final long AHEAD = 5_000_000L;

    private static ULID stamp(CorrelationId id) {
        return id.stamp().unwrap();
    }

    @Test
    void next_idsWithinOneMillisecond_sortInMintOrder() {
        var ids = SubmissionIds.submissionIds(() -> AHEAD);
        var minted = IntStream.range(0, 1_000).mapToObj(_ -> stamp(ids.next())).toList();

        assertThat(minted).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void next_clockBehindRaisedFloor_isAboveTheFloor() {
        var floor = ULID.ulidAbove(ULID.NIL, AHEAD);
        var ids = SubmissionIds.submissionIds(() -> BEHIND);

        assertThat(stamp(ids.next())).isLessThan(floor);
        ids.raiseTo(floor);

        assertThat(stamp(ids.next())).isGreaterThan(floor);
        assertThat(stamp(ids.next())).isGreaterThan(floor);
    }

    @Test
    void raiseTo_lowerStampThanKnown_doesNotLowerTheFloor() {
        var floor = ULID.ulidAbove(ULID.NIL, AHEAD);
        var ids = SubmissionIds.submissionIds(() -> BEHIND);

        ids.raiseTo(floor);
        ids.raiseTo(ULID.ulidAbove(ULID.NIL, BEHIND));

        assertThat(stamp(ids.next())).isGreaterThan(floor);
    }

    @Test
    void next_manyNodesGivenOneFloor_mintDifferentIds() {
        var floor = ULID.ulidAbove(ULID.NIL, AHEAD);
        var minted = new HashSet<CorrelationId>();

        for (int node = 0; node < 100; node++) {
            var ids = SubmissionIds.submissionIds(() -> BEHIND);

            ids.raiseTo(floor);
            minted.add(ids.next());
        }

        assertThat(minted).hasSize(100);
    }

    @Test
    void next_clockPastTheFloor_usesTheClock() {
        var ids = SubmissionIds.submissionIds(() -> AHEAD);

        ids.raiseTo(ULID.ulidAbove(ULID.NIL, BEHIND));

        assertThat(stamp(ids.next()).timestamp()).isEqualTo(AHEAD);
    }

    @Test
    void next_floorWithFullCounter_movesToTheNextMillisecond() {
        var bytes = ULID.ulidAbove(ULID.NIL, AHEAD).toBytes();

        bytes[6] = (byte) 0xFF;
        bytes[7] = (byte) 0xFF;

        var ids = SubmissionIds.submissionIds(() -> BEHIND);

        ids.raiseTo(ULID.fromBytes(bytes).unwrap());

        assertThat(stamp(ids.next()).timestamp()).isEqualTo(AHEAD + 1);
    }

    @Test
    void stamp_idNotMintedForASubmission_isAbsent() {
        assertThat(CorrelationId.emptyCorrelationId().stamp().isPresent()).isFalse();
    }
}
