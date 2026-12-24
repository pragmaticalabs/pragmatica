// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.deployment.validation.ReplicationPreflight;
import org.pragmatica.aether.deployment.validation.StreamValidationFailure;
import org.pragmatica.aether.deployment.validation.StreamValidationFailures;
import org.pragmatica.aether.deployment.validation.TopicSectionPreflight;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108 (C-2108-1): each cause type that embeds another cause's text declares a FIXED client text naming its failure
/// class. The stored text carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
///
/// #4080 (C-2108-2): a type that holds a cause derives its client text from the held cause's `clientMessage()`, never from its
/// `message()`. The held cause hides the sentinel in `message()` and gives its own `clientMessage()`.
class FixedClientTextDeploymentTest {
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
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("ReplacementConfigUnparseable", new ReplacementConfigUnparseable(SENTINEL))),
                      FixedClientTextDeploymentTest::assertHidesSentinel);
    }

    @TestFactory
    Stream<DynamicTest> heldCause_clientTextDerivesFromTheHeldClientText() {
        return stream(Stream.of(named("ClusterReplication.ClusterEventsFactorsRefused", new ClusterReplication.ClusterEventsFactorsRefused(3, HELD)),
                                named("ReplicationPreflight.ReplicationPreflightFailure",
                                      new ReplicationPreflight.ReplicationPreflightFailure("slice", "stream", "orders", HELD)),
                                named("TopicSectionPreflight.TopicSectionRefused", new TopicSectionPreflight.TopicSectionRefused("slice", "orders", HELD)),
                                named("StreamValidationFailure", StreamValidationFailure.streamValidationFailure("[streams.orders]", "rule", HELD)),
                                named("StreamValidationFailures", failuresHolding(HELD))),
                      FixedClientTextDeploymentTest::assertDerivesFromHeldClientText);
    }

    /// The per-field text a client needs survives: a failure raised by a validator rule carries schema-only text (section and key
    /// names), which is its own message, not a throwable's, so it stays in the client text.
    @Test
    void schemaOnlyFailure_keepsItsFieldText() {
        var failures = StreamValidationFailures.streamValidationFailures(List.of(StreamValidationFailure.streamValidationFailure("[streams.orders]",
                                                                                                                                 "partitions-invalid",
                                                                                                                                 "partitions must be at least 1")),
                                                                         List.of());

        assertThat(failures.clientMessage()).contains("[partitions-invalid] [streams.orders] — partitions must be at least 1");
    }

    private static StreamValidationFailures failuresHolding(Cause cause) {
        return StreamValidationFailures.streamValidationFailures(List.of(StreamValidationFailure.streamValidationFailure("[streams.orders]", "rule", cause)),
                                                                 List.of());
    }

    private static void assertDerivesFromHeldClientText(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT);
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
