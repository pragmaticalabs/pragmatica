// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108: a failed decode answers the held cause's `clientMessage()`, never its `message()`; a caught throwable is no
/// typed diagnostic, so it keeps the fixed text.
class CodecErrorClientMessageTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    private record Typed(String message, String clientMessage) implements Cause {}

    @Test
    void deserializationFailed_overATypedSource_answersTheSourcesClientText() {
        var error = CodecError.deserializationFailed(SENTINEL, new Typed(SENTINEL, "expected Order at items[0]"));

        assertThat(error.clientMessage()).isEqualTo("expected Order at items[0]");
        assertThat(error.message()).contains(SENTINEL);
    }

    @Test
    void deserializationFailed_overACaughtThrowable_keepsTheFixedText() {
        var error = CodecError.fromDeserializationThrowable(new IllegalStateException(SENTINEL));

        assertThat(error.clientMessage()).isEqualTo("Deserialization failed").doesNotContain(SENTINEL);
    }

    @Test
    void deserializationFailed_withoutASource_keepsTheFixedText() {
        assertThat(new CodecError.DeserializationFailed(SENTINEL, Option.none()).clientMessage())
            .isEqualTo("Deserialization failed");
    }
}
