// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;

/// #4080 (C-2108-2): each durable-entity cause type that holds a cause derives its client text from the held cause's
/// `clientMessage()`, never from its `message()`. The held cause hides the sentinel in `message()` (the control: the type's own
/// `message()` keeps it for logs) and gives its own `clientMessage()`.
class FixedClientTextDurableEntityTest {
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
    Stream<DynamicTest> heldCause_clientTextDerivesFromTheHeldClientText() {
        return stream(Stream.of(named("EntityLogError.FoldFailed", new EntityLogError.FoldFailed("keyspace", 0, HELD)),
                                named("EntityLogError.ReplicationBarrierUnmet", new EntityLogError.ReplicationBarrierUnmet("keyspace", 0, 7L, 2, HELD)),
                                named("EntityProvisioningError.ReplicationRefused", new EntityProvisioningError.ReplicationRefused(HELD)),
                                named("EntityProvisioningError.LogUnavailable", new EntityProvisioningError.LogUnavailable("keyspace", HELD))),
                      FixedClientTextDurableEntityTest::assertDerivesFromHeldClientText);
    }

    private static void assertDerivesFromHeldClientText(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT);
    }
}
