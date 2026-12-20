// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember.ports;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.ember.EmberAppNotPackaged;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108 (C-2108-1): each cause type that embeds another cause's text declares a FIXED client text naming its failure
/// class. The stored text carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
class FixedClientTextEmberTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("EmberAppNotPackaged", EmberAppNotPackaged.emberAppNotPackaged("org.example:app:1.0", true, SENTINEL, List.of())),
                                named("PortError.CleanupFailed", PortError.CleanupFailed.FACTORY.apply(7000, SENTINEL, SENTINEL)),
                                named("PortError.StartFailed", PortError.StartFailed.FACTORY.apply(7000, SENTINEL)),
                                named("PortError.BindCollisionsExhausted", PortError.BindCollisionsExhausted.FACTORY.apply(3, SENTINEL))),
                      FixedClientTextEmberTest::assertHidesSentinel);
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
