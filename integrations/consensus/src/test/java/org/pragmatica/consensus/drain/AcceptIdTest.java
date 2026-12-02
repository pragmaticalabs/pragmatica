// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The identity survives the halves: same UUID, same `AcceptId`; a different UUID, a different one (CTO ruling on
/// `acceptId`, 2026-11-29).
class AcceptIdTest {
    @Test
    void uuid_roundTripsTheUuid() {
        var uuid = UUID.randomUUID();

        assertThat(AcceptId.acceptId(uuid).uuid()).isEqualTo(uuid);
    }

    @Test
    void acceptId_sameUuid_isEqual() {
        var uuid = UUID.randomUUID();

        assertThat(AcceptId.acceptId(uuid)).isEqualTo(AcceptId.acceptId(new UUID(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits())));
    }

    @Test
    void acceptId_differentUuid_isNotEqual_inEitherHalf() {
        var base = new UUID(1L, 2L);

        assertThat(AcceptId.acceptId(base)).isNotEqualTo(AcceptId.acceptId(new UUID(1L, 3L)));
        assertThat(AcceptId.acceptId(base)).isNotEqualTo(AcceptId.acceptId(new UUID(9L, 2L)));
    }
}
