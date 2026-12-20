// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.validation;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;

/// #4080 (C-2108-2): every `StreamResourceValidator` site that reports a held cause as a [StreamValidationFailure] derives the
/// failure's client text from that cause's `clientMessage()`, never from its `message()`; `SliceRoutes.rejectedStreamBindings`
/// sends `clientMessage()` to the deploy client. The held cause hides the sentinel in `message()` (the control: the failure's own
/// `message()` keeps it for logs) and gives its own `clientMessage()`. The sites are driven through the static helpers each one
/// calls, because the real held causes (a refused alias, a replication refusal) carry no text that differs between the two.
class StreamResourceValidatorClientTextTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final String HELD_CLIENT_TEXT = "held client text";
    private static final Cause HELD = new Cause() {
        @Override
        public String message() {
            return SENTINEL;
        }

        @Override
        public String clientMessage() {
            return HELD_CLIENT_TEXT;
        }
    };

    @TestFactory
    Stream<DynamicTest> heldCauseSites_clientTextDerivesFromTheHeldClientText() {
        return stream(Stream.of(named("guardOwnedName", StreamResourceValidator.ownedNameFailure("orders", HELD)),
                                named("guardCoreCount", StreamResourceValidator.coreCountFailure("orders", HELD)),
                                named("consumerFailure", StreamResourceValidator.consumerFailure("orders", HELD)),
                                named("flattenInto default", StreamResourceValidator.flattenFailures(HELD).getFirst())),
                      StreamResourceValidatorClientTextTest::assertDerivesFromHeldClientText);
    }

    @TestFactory
    Stream<DynamicTest> prefixedSites_keepTheirPrefixInTheClientText() {
        return stream(Stream.of(named("guardOwnedName", StreamResourceValidator.ownedNameFailure("orders", HELD)),
                                named("guardCoreCount", StreamResourceValidator.coreCountFailure("orders", HELD))),
                      failure -> assertThat(failure.clientMessage()).isEqualTo("Stream resource 'orders': " + HELD_CLIENT_TEXT));
    }

    private static void assertDerivesFromHeldClientText(StreamValidationFailure failure) {
        assertThat(failure.message()).contains(SENTINEL);
        assertThat(failure.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT);
    }
}
