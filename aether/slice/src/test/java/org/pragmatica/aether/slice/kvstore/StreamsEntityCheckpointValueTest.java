// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CheckpointBlockId;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.EntityCheckpointValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The entity checkpoint advances in the order `(ownerEpoch, throughOffset)`: `EntityCheckpointValue` is `ScopedMonotonic`, enforced by the existing
/// applier arm. Within one epoch it never regresses, because the retention floor reclaims the log below the committed claim. Each case pins WHICH
/// value is committed afterwards.
class StreamsEntityCheckpointValueTest {
    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static final OwnerEpoch EARLIER = OwnerEpoch.ownerEpoch(1, 9).unwrap();
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(2, 3).unwrap();
    private static final OwnerEpoch LATER = OwnerEpoch.ownerEpoch(2, 4).unwrap();

    private static EntityCheckpointValue checkpoint(long throughOffset, String digit) {
        return checkpoint(EPOCH, throughOffset, digit);
    }

    private static EntityCheckpointValue checkpoint(OwnerEpoch epoch, long throughOffset, String digit) {
        return EntityCheckpointValue.entityCheckpointValue(throughOffset, epoch, CheckpointBlockId.checkpointBlockId(digit.repeat(64)).unwrap(), 1_000L);
    }

    @Test
    void throughOffsetBelowTheCommittedOne_isRefused() {
        var committed = checkpoint(500, "a");

        kv.put(committed);
        kv.put(checkpoint(499, "b"));

        assertThat(kv.stored()).as("a lower claim landing second").isEqualTo(committed);
    }

    @Test
    void equalOrHigherThroughOffset_isAdmitted() {
        var higher = checkpoint(501, "c");

        kv.put(checkpoint(500, "a"));
        kv.put(checkpoint(500, "b"));
        kv.put(higher);

        assertThat(kv.stored()).as("the control: an equal claim and then an advance").isEqualTo(higher);
    }

    @Test
    void lowerThroughOffsetUnderALaterEpoch_replacesTheCommittedOne() {
        var later = checkpoint(LATER, 10, "b");

        kv.put(checkpoint(EPOCH, 500, "a"));
        kv.put(later);

        assertThat(kv.stored()).as("the first checkpoint of a log that began again").isEqualTo(later);
    }

    @Test
    void higherThroughOffsetUnderAnEarlierEpoch_isRefused() {
        var committed = checkpoint(EPOCH, 500, "a");

        kv.put(committed);
        kv.put(checkpoint(EARLIER, 900, "b"));

        assertThat(kv.stored()).as("a late claim of the replaced log; its seq is higher, its term lower").isEqualTo(committed);
    }
}
