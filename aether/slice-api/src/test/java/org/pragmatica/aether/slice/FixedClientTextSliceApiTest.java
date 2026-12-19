// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// #4080 (C-2108-2): `StreamPublisher.StreamPublisherError.PrecedingEventFailed` holds the cause of the earlier failed event and
/// derives its client text from that cause's `clientMessage()`, never from its `message()`. The held cause hides the sentinel in
/// `message()` (the control: the type's own `message()` keeps it for logs) and gives its own `clientMessage()`.
class FixedClientTextSliceApiTest {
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

    @Test
    void precedingEventFailed_clientTextDerivesFromTheHeldClientText() {
        var failed = StreamPublisher.StreamPublisherError.PrecedingEventFailed.precedingEventFailed(3, HELD);

        assertThat(failed.message()).contains(SENTINEL);
        assertThat(failed.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT).contains("partition 3");
    }
}
