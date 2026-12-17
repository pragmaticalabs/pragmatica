// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.slice.stream.StreamIdentityCodecs.roundTrip;

/// The remaining identity types survive the generated registry's round trip, including the sealed `ReadOrigin`.
class ReadOriginAndGroupIdCodecTest {
    @Test
    void readOrigin_roundTrips_everyVariant() {
        var at = ReadOrigin.At.at(StreamUid.streamUid(11L, 22L), OwnerEpoch.ownerEpoch(3, 4).unwrap(), 99L);

        assertThat((ReadOrigin) roundTrip(ReadOrigin.Earliest.earliest())).isEqualTo(ReadOrigin.Earliest.earliest());
        assertThat((ReadOrigin) roundTrip(ReadOrigin.Latest.latest())).isEqualTo(ReadOrigin.Latest.latest());
        assertThat((ReadOrigin) roundTrip(at)).isEqualTo(at);
    }

    @Test
    void consumerGroupId_roundTrips_withAndWithoutBlueprintVersion() {
        var unversioned = ConsumerGroupId.consumerGroupId("orders", "billing", Option.none());
        var versioned = ConsumerGroupId.consumerGroupId("orders", "billing", Option.some("1.2.0"));

        assertThat(roundTrip(unversioned)).isEqualTo(unversioned);
        assertThat(roundTrip(versioned)).isEqualTo(versioned);
    }
}
