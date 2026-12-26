// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.slice.kvstore.AetherKey_CapacityAdmissionKeyCodec;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue_AdmissionStateCodec;
import org.pragmatica.aether.slice.kvstore.AetherValue_CapacityAdmissionValueCodec;
import org.pragmatica.aether.slice.kvstore.AetherValue_CapacityReservationValueCodec;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins the bytes of a capacity reservation, both ways. The generated codecs are positional, so a change here is a change of what every node decodes: the
/// provider's instance id (#2146) is followed by the admission (#4778), the last field. The wire generation did not move for it (O-1216-WIRE: until GA nodes of different versions never share a
/// cluster). The admission marker is a value of its own (`CapacityAdmissionValue`) and nests this one.
class CapacityReservationWireCompatibilityTest {
    private static final SliceCodec CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final CapacityReservationValue VALUE = new CapacityReservationValue("west", "", "core", CapacityReservationPhase.OBSERVED);
    private static final CapacityReservationValue CONFIRMED = VALUE.withInstanceId("i-1");
    /// The encoding of the four fields both values share: tag 1691, "west", "", "core", then the phase (tag 1692, ordinal 1 = OBSERVED).
    private static final String SHARED_BYTES = "9b0d11047765737411001104636f72659c0d01";
    /// Tag 3390, before the ordinal of the admission.
    private static final String ADMISSION_TAG = "be1a";

    @Test
    void aReservation_encodesItsFieldsInOrder_theAdmissionLast() {
        assertThat(encoded(VALUE)).startsWith(SHARED_BYTES).endsWith(ADMISSION_TAG + "05");
        assertThat(encoded(CONFIRMED)).startsWith(SHARED_BYTES).endsWith("1103692d31" + ADMISSION_TAG + "05");
        assertThat(encoded(VALUE.withAdmission(AdmissionState.NOT_ADMITTED))).endsWith(ADMISSION_TAG + "00");
        assertThat(encoded(CONFIRMED)).isNotEqualTo(encoded(VALUE));
    }

    @Test
    void aReservation_decodesWithTheInstanceIdItWasWrittenWith() {
        assertThat((CapacityReservationValue) CODEC.decode(CODEC.encode(VALUE))).isEqualTo(VALUE);
        assertThat((CapacityReservationValue) CODEC.decode(CODEC.encode(CONFIRMED))).isEqualTo(CONFIRMED);
    }

    @ParameterizedTest
    @EnumSource(AdmissionState.class)
    void aReservation_decodesWithTheAdmissionItWasWrittenWith(AdmissionState admission) {
        var written = CONFIRMED.withAdmission(admission);

        assertThat((CapacityReservationValue) CODEC.decode(CODEC.encode(written))).isEqualTo(written);
    }

    /// An admission this node cannot name reads as UNKNOWN, which is not NOT_ADMITTED.
    @Test
    void anAdmissionThisNodeCannotName_readsAsUnknown() {
        var bytes = CODEC.encode(CONFIRMED);

        bytes[bytes.length - 1] = 42;

        assertThat(((CapacityReservationValue) CODEC.decode(bytes)).admission()).isEqualTo(AdmissionState.UNKNOWN);
    }

    private static String encoded(CapacityReservationValue value) {
        return HexFormat.of().formatHex(CODEC.encode(value));
    }

    /// The tags of the admission marker are pinned in `SystemTags`: 2134..2137 belong to the rolling-upgrade run state (#1543 F1/F2, open PRs), so the pair is
    /// 2138/2139; the reservation keeps its tag.
    @Test
    void theAdmissionMarkerAndTheReservationCarryTheirPinnedTags() {
        assertThat(AetherKey_CapacityAdmissionKeyCodec.TAG).isEqualTo(2138);
        assertThat(AetherValue_CapacityAdmissionValueCodec.TAG).isEqualTo(2139);
        assertThat(AetherValue_CapacityReservationValueCodec.TAG).isEqualTo(1691);
        assertThat(AetherValue_AdmissionStateCodec.TAG).isEqualTo(3390);
    }
}
