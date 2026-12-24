// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4081 (O-1219-4081): a step that threw keeps the throwable's text in `message()` for the node log and hides it from `clientMessage()`.
class HoldsThrowableNodeTest {
    private static final String SENTINEL = "SENTINEL-4081-node-exception-text";

    @Test
    void threw_clientMessageNeverCarriesTheThrowableMessage() {
        var threw = NodeStopSequence.Threw.threw(new IllegalStateException(SENTINEL));

        assertThat(threw.message()).contains(SENTINEL);
        assertThat(threw.clientMessage()).doesNotContain(SENTINEL);
    }
}
