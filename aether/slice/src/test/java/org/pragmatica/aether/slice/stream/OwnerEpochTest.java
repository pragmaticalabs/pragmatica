// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.CODEC;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.epochBytes;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.roundTrip;

/// I-9, no sentinel epoch: an `OwnerEpoch` below `(1, 1)` in either component is refused on the Java path and on the codec
/// decode path, which rebuilds the record through the canonical constructor.
class OwnerEpochTest {
    private static final long[][] SENTINELS = {{0, 1}, {1, 0}, {0, 0}, {-1, 1}, {1, -1}, {-1, -1}, {Long.MIN_VALUE, 1}, {1, Long.MIN_VALUE}};

    @Nested
    class JavaPath {
        @Test
        void ownerEpoch_refusesAnyComponentBelowOne() {
            for (var pair : SENTINELS) {
                assertThat(OwnerEpoch.ownerEpoch(pair[0], pair[1]).isFailure()).as("factory (%d, %d)", pair[0], pair[1]).isTrue();
                assertThatThrownBy(() -> new OwnerEpoch(pair[0], pair[1])).as("constructor (%d, %d)", pair[0], pair[1])
                                                                          .isInstanceOf(IllegalArgumentException.class);
            }
        }

        @Test
        void ownerEpoch_acceptsTheMinimum() {
            assertThat(OwnerEpoch.ownerEpoch(1, 1).unwrap()).isEqualTo(OwnerEpoch.ownerEpoch(1, 1).unwrap());
        }

        @Test
        void compareTo_ordersByTermThenSeq() {
            var low = OwnerEpoch.ownerEpoch(1, 9).unwrap();
            var sameTermHigherSeq = OwnerEpoch.ownerEpoch(1, 10).unwrap();
            var higherTerm = OwnerEpoch.ownerEpoch(2, 1).unwrap();

            assertThat(low).isLessThan(sameTermHigherSeq);
            assertThat(sameTermHigherSeq).isLessThan(higherTerm);
        }
    }

    @Nested
    class CodecPath {
        @Test
        void decode_roundTripsAValidEpoch() {
            var original = OwnerEpoch.ownerEpoch(7, 42).unwrap();

            assertThat(roundTrip(original)).isEqualTo(original);
        }

        @Test
        void decode_acceptsForgedBytesCarryingAValidEpoch() {
            assertThat((OwnerEpoch) CODEC.read(epochBytes(3, 5))).isEqualTo(OwnerEpoch.ownerEpoch(3, 5).unwrap());
        }

        @Test
        void decode_refusesAnyComponentBelowOne() {
            for (var pair : SENTINELS) {
                assertThatThrownBy(() -> CODEC.read(epochBytes(pair[0], pair[1]))).as("wire bytes (%d, %d)", pair[0], pair[1])
                                                                                  .satisfies(thrown -> assertThat(rootCause(thrown)).isInstanceOf(IllegalArgumentException.class));
            }
        }
    }

    private static Throwable rootCause(Throwable thrown) {
        return thrown.getCause() == null
               ? thrown
               : rootCause(thrown.getCause());
    }
}
