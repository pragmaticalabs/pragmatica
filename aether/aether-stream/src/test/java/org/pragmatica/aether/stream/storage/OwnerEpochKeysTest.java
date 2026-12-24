// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.stream.storage.PartitionStorageError.EpochKeyMalformed;
import org.pragmatica.storage.AppendLog.EpochKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;

class OwnerEpochKeysTest {
    @Test
    void keyOf_andEpochOf_roundTrip() {
        var written = epoch(12, 345);

        assertThat(OwnerEpochKeys.keyOf(written).flatMap(OwnerEpochKeys::epochOf).unwrap()).isEqualTo(written);
        assertThat(OwnerEpochKeys.keyOf(written).unwrap().token()).isEqualTo("t12.345");
    }

    @Test
    void epochOf_aMalformedToken_isEpochKeyMalformed() {
        for (var token : new String[]{"garbage", "t1", "t1.", "t.2", "x1.2", "t1.2.3", "t-1.2"}) {
            var key = EpochKey.epochKey(token).unwrap();

            assertThat(failureOf(OwnerEpochKeys.epochOf(key))).isInstanceOf(EpochKeyMalformed.class);
        }
    }

    @Test
    void order_followsOnlyAStrictlyGreaterEpoch() {
        var low = OwnerEpochKeys.keyOf(epoch(1, 9)).unwrap();
        var high = OwnerEpochKeys.keyOf(epoch(2, 1)).unwrap();
        var malformed = EpochKey.epochKey("garbage").unwrap();

        assertThat(OwnerEpochKeys.ORDER.follows(high, low)).isTrue();
        assertThat(OwnerEpochKeys.ORDER.follows(low, high)).isFalse();
        assertThat(OwnerEpochKeys.ORDER.follows(high, high)).isFalse();
        assertThat(OwnerEpochKeys.ORDER.follows(malformed, low)).isFalse();
        assertThat(OwnerEpochKeys.ORDER.follows(high, malformed)).isFalse();
    }
}
