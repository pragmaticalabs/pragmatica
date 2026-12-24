// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CheckpointBlockId;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.EntityCheckpointValue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The entity checkpoint never regresses: `EntityCheckpointValue` is `MonotonicFenced` on `throughOffset`, enforced by the existing applier arm,
/// because the retention floor reclaims the log below the committed claim. Each case pins WHICH value is committed afterwards.
class StreamsEntityCheckpointValueTest {
    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static EntityCheckpointValue checkpoint(long throughOffset, String digit) {
        return EntityCheckpointValue.entityCheckpointValue(throughOffset, CheckpointBlockId.checkpointBlockId(digit.repeat(64)).unwrap(), 1_000L);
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
}
