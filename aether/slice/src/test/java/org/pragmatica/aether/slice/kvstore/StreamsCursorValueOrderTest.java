// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CursorValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// A-STR-1 Q7: the cursor order is `(rewindGen, offset)`, enforced by the existing `ScopedMonotonic` arm of the applier through
/// `CursorValue.scope()` (the `rewindGen`) and `watermark()` (the `offset`). `ownerEpoch` is recorded lineage and takes no part in the order.
/// Each case pins WHICH value is committed afterwards, not merely that one remains.
class StreamsCursorValueOrderTest {
    private static final OwnerEpoch EPOCH_1 = OwnerEpoch.ownerEpoch(1, 1).unwrap();
    private static final OwnerEpoch EPOCH_2 = OwnerEpoch.ownerEpoch(1, 2).unwrap();
    private StreamsKvHarness kv;

    @BeforeEach
    void setUp() {
        kv = new StreamsKvHarness();
    }

    private static CursorValue cursor(long offset, OwnerEpoch ownerEpoch, long rewindGen) {
        return CursorValue.cursorValue(offset, ownerEpoch, rewindGen, 1_000L, 7L);
    }

    @Test
    void sameRewindGen_withALowerOffset_isRefused() {
        var committed = cursor(50, EPOCH_1, 1);

        kv.put(committed);
        kv.put(cursor(49, EPOCH_1, 1));

        assertThat(kv.stored()).as("a late commit inside the scope").isEqualTo(committed);
    }

    @Test
    void lowerRewindGen_withAHigherOffset_isRefused() {
        var committed = cursor(50, EPOCH_1, 2);

        kv.put(committed);
        kv.put(cursor(900, EPOCH_1, 1));

        assertThat(kv.stored()).as("an older rewind generation never wins on offset").isEqualTo(committed);
    }

    @Test
    void higherOwnerEpoch_withALowerOffsetAndTheSameRewindGen_isRefused() {
        var committed = cursor(50, EPOCH_1, 1);

        kv.put(committed);
        kv.put(cursor(10, EPOCH_2, 1));

        assertThat(kv.stored()).as("ownerEpoch takes no part in the order").isEqualTo(committed);
    }

    @Test
    void higherRewindGen_mayLowerTheOffset() {
        var rewound = cursor(10, EPOCH_1, 2);

        kv.put(cursor(50, EPOCH_1, 1));
        kv.put(rewound);

        assertThat(kv.stored()).as("an operator rewind mints a newer rewindGen").isEqualTo(rewound);
    }

    @Test
    void sameRewindGen_withAnEqualOrHigherOffset_isAdmitted() {
        var advanced = cursor(51, EPOCH_2, 1);

        kv.put(cursor(50, EPOCH_1, 1));
        kv.put(cursor(50, EPOCH_1, 1));
        kv.put(advanced);

        assertThat(kv.stored()).as("the control: an advance, whatever the ownerEpoch").isEqualTo(advanced);
    }
}
