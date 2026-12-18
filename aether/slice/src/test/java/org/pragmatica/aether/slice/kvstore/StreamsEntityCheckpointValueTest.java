// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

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

    private static EntityCheckpointValue checkpoint(long throughOffset, String blockIdHex) {
        return EntityCheckpointValue.entityCheckpointValue(throughOffset, blockIdHex, 1_000L);
    }

    @Test
    void throughOffsetBelowTheCommittedOne_isRefused() {
        var committed = checkpoint(500, "aa");

        kv.put(committed);
        kv.put(checkpoint(499, "bb"));

        assertThat(kv.stored()).as("a lower claim landing second").isEqualTo(committed);
    }

    @Test
    void equalOrHigherThroughOffset_isAdmitted() {
        var higher = checkpoint(501, "cc");

        kv.put(checkpoint(500, "aa"));
        kv.put(checkpoint(500, "bb"));
        kv.put(higher);

        assertThat(kv.stored()).as("the control: an equal claim and then an advance").isEqualTo(higher);
    }
}
